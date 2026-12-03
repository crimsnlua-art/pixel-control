package com.pixelrelay.sender

import com.pixelrelay.core.Clock
import com.pixelrelay.core.LedgerItem
import com.pixelrelay.core.LedgerSnapshot
import com.pixelrelay.core.MetaStore
import com.pixelrelay.core.PixelStatus
import com.pixelrelay.core.Reason
import com.pixelrelay.core.SendState
import com.pixelrelay.core.SenderLedger
import org.json.JSONObject

/**
 * 픽셀의 변화 기록(seq)을 주력 폰 장부에 반영한다 (설계서 7절 상태 보고).
 * 받은 seq 에 빈틈이 있으면 표시해 두었다가 다음 LAN 연결 때 /ledger?since= 로 전부 맞춘다.
 */
class LedgerSync(private val ledger: SenderLedger, private val meta: MetaStore) {
    companion object {
        const val KEY_LAST = "syncLastSeq"
        const val KEY_NEEDS_FULL = "syncNeedsFull"
        /** 마지막으로 완전히 반영한 스냅숏의 시각(픽셀 시계)과 반영한 때(이 폰 시계) */
        const val KEY_SNAP_SEEN = "syncSnapSeenAt"
        const val KEY_SNAP_APPLIED_AT = "syncSnapAppliedAt"
        /** 0.3.1 로 올라온 시점의 체크포인트(lastSeq). rseq 가 없는 항목의 하한으로 쓰며, 처음 한 번만 고정한다. */
        const val KEY_UPGRADE_FLOOR = "syncUpgradeFloor"
    }

    private suspend fun ensureFloor() {
        if (meta.getLong(KEY_UPGRADE_FLOOR) == null) meta.putLong(KEY_UPGRADE_FLOOR, lastSeq())
    }

    /**
     * 허용된 전이일 때만 시도한다. 허용 안 되는 전이를 tryTransition 에 맡기면 안쪽 트랜잭션이 실패 표시가 되어
     * 바깥 applyDriveDoc 트랜잭션 전체가 롤백된다 -> 진입 전에 전이표로 먼저 거른다.
     */
    private suspend fun move(sha: String, cur: SendState, to: SendState, reason: String? = null) {
        if (cur == to || !com.pixelrelay.core.Transitions.allowed(cur, to)) return
        ledger.tryTransition(sha, to, reason)
    }

    /** 변화 목록이 내가 아는 seq 다음부터 원격 seq 까지 이어 줄 수 있는가(스냅숏 없이도 빈틈이 안 생기는가). */
    suspend fun covers(items: List<LedgerItem>, remoteSeq: Long): Boolean {
        val last = lastSeq()
        return remoteSeq <= last || items.any { it.seq == last + 1 }
    }

    /**
     * 드라이브 경유 반영(§21): (있으면) 스냅숏의 항목별 상태를 반영하고, 전부 반영됐으면 lastSeq 를 스냅숏 maxSeq 까지 올린 뒤,
     * 최근 변화 목록을 이어 붙이고, 내 seq 가 원격 seq 에 닿았으면 needsFull 을 끈다.
     * - 항목의 마지막 변화 seq(SnapItem.seq)가 이 폰이 이미 반영한 그 sha 의 원격 seq(rseq) 이하이면 건너뛴다(오래된 상태가 재전송 회차를 되돌리지 못하게).
     * - 반영 못 한 항목이 하나라도 있으면 체크포인트(lastSeq·needsFull·스냅숏 마커)를 완료로 보지 않고 needsFull 을 켜 둔다.
     * - 장부 반영·체크포인트·스냅숏 마커는 한 DB 트랜잭션이다(중간에 실패하면 전부 되돌려진다).
     * @return 스냅숏을 완전히 반영했으면 true(스냅숏이 없으면 false)
     */
    suspend fun applyDriveDoc(snapshot: LedgerSnapshot?, changes: List<LedgerItem>, remoteSeq: Long, nowMs: Long = 0L): Boolean =
        ledger.inTransaction {
            ensureFloor()
            var complete = false
            if (snapshot != null) {
                complete = applySnapshotItems(snapshot)
                if (complete) {
                    if (snapshot.maxSeq > lastSeq()) meta.putLong(KEY_LAST, snapshot.maxSeq)
                    meta.putLong(KEY_SNAP_SEEN, snapshot.at)
                    meta.putLong(KEY_SNAP_APPLIED_AT, nowMs)
                }
            }
            applyChanges(changes)
            noteRemoteSeq(remoteSeq)
            if (snapshot != null && !complete) meta.putLong(KEY_NEEDS_FULL, 1)
            else if (lastSeq() >= remoteSeq) meta.putLong(KEY_NEEDS_FULL, 0)
            complete
        }

    private suspend fun applySnapshotItems(snapshot: LedgerSnapshot): Boolean {
        val mine = ledger.all().associateBy { it.sha }
        var complete = true
        for (item in snapshot.items) {
            val e = mine[item.sha] ?: continue
            if (item.seq > 0 && item.seq <= remoteSeqOf(item.sha)) continue   // 이미 반영한(또는 더 새로운) 상태
            applyState(item.sha, item.state, e.stateEnum, fromSnapshot = true)
            val after = ledger.get(item.sha)?.stateEnum ?: continue
            if (!reflected(after, item.state)) complete = false else if (item.seq > 0) markRemoteSeq(item.sha, item.seq)
        }
        return complete
    }

    /** 스냅숏 상태가 이 폰 항목에 "이미 닿았는가". 건너뜀·실패처럼 더는 못 움직이는 항목은 닿은 것으로 본다. */
    private fun reflected(cur: SendState, remoteState: String): Boolean {
        fun rank(s: SendState) = when (s) {
            SendState.WAITING, SendState.SENDING_LAN, SendState.UPLOADING_DRIVE, SendState.IN_DRIVE, SendState.RESEND_PENDING -> 0
            SendState.RECEIVED -> 1
            SendState.VANISHED_UNKNOWN -> 2
            SendState.PHOTOS_CONFIRMED -> 3
            SendState.FAILED, SendState.SKIPPED -> 99
        }
        return when (remoteState) {
            "PUBLISHED" -> rank(cur) >= 1
            "VANISHED_UNKNOWN" -> rank(cur) >= 2
            "PHOTOS_CONFIRMED", "CLEANED" -> rank(cur) >= 3
            "RESEND_REQUESTED" -> cur != SendState.RESEND_PENDING
            else -> true
        }
    }

    /** 이 sha 의 원격 seq 하한: 항목별 기록(rseq)과 업그레이드 시점 체크포인트 중 큰 값 */
    private suspend fun remoteSeqOf(sha: String): Long = maxOf(meta.getLong("rseq:$sha") ?: 0L, meta.getLong(KEY_UPGRADE_FLOOR) ?: 0L)
    private suspend fun markRemoteSeq(sha: String, seq: Long) { if (seq > (meta.getLong("rseq:$sha") ?: 0L)) meta.putLong("rseq:$sha", seq) }

    suspend fun lastSeq(): Long = meta.getLong(KEY_LAST) ?: 0L
    suspend fun needsFull(): Boolean = (meta.getLong(KEY_NEEDS_FULL) ?: 0L) == 1L

    /** 변화 목록을 반영한다. 빈틈이 있으면 true. */
    suspend fun applyChanges(items: List<LedgerItem>): Boolean {
        ensureFloor()
        var last = lastSeq()
        var gap = false
        for (it in items.sortedBy { x -> x.seq }) {
            if (it.seq <= last) continue
            applyState(it)
            if (!gap && it.seq == last + 1) last = it.seq else gap = true
        }
        meta.putLong(KEY_LAST, last)
        if (gap) meta.putLong(KEY_NEEDS_FULL, 1)
        return gap
    }

    /** 상태 객체의 seq 가 내가 아는 것보다 앞서는데 변화 목록이 못 메웠으면 빈틈으로 본다. */
    suspend fun noteRemoteSeq(seq: Long) {
        if (seq > lastSeq()) meta.putLong(KEY_NEEDS_FULL, 1)
    }

    /** LAN 연결 때: /ledger 를 끝까지 따라가 빈틈 없이 맞춘다. */
    suspend fun syncViaLan(api: PixelApi) {
        while (true) {
            val last = lastSeq()
            val page = api.ledger(last, 500)
            if (page.items.isEmpty()) break
            applyChanges(page.items)
            if (!page.hasMore) break
            if (lastSeq() == last) break // 진전 없음(안전장치)
        }
        val remote = runCatching { api.status().seq }.getOrNull()
        if (remote == null || lastSeq() >= remote) meta.putLong(KEY_NEEDS_FULL, 0)
    }

    private suspend fun applyState(it: LedgerItem) {
        val e = ledger.get(it.sha) ?: return
        if (it.seq <= remoteSeqOf(it.sha)) return   // 이미 더 새로운 원격 상태를 반영함(오래된 변화가 되돌리지 못하게)
        applyState(e.sha, it.state, e.stateEnum, fromSnapshot = false)
        markRemoteSeq(it.sha, it.seq)
    }

    private suspend fun applyState(sha: String, state: String, cur: SendState, fromSnapshot: Boolean) {
        when (state) {
            "PUBLISHED" -> {
                // 다시 보내기 요청 중인데 픽셀이 이미 새로 받았다면(RESEND_REQUESTED 변화를 놓침) 먼저 허용 확인으로 되돌린 뒤 도착 처리
                if (cur == SendState.RESEND_PENDING) ledger.resendConfirmed(sha)
                val now = ledger.get(sha)?.stateEnum ?: return
                move(sha, now, SendState.RECEIVED)
            }
            "PHOTOS_CONFIRMED", "CLEANED" -> move(sha, cur, SendState.PHOTOS_CONFIRMED)
            "VANISHED_UNKNOWN" ->
                // 스냅숏은 시각이 없어 사용자의 "다시 보내기" 요청(RESEND_PENDING)보다 오래됐을 수 있다 -> 되돌리지 않는다
                if (!(fromSnapshot && cur == SendState.RESEND_PENDING)) move(sha, cur, SendState.VANISHED_UNKNOWN)
            // 픽셀이 다시 받기를 허용했음이 확인됨 -> RESEND_PENDING 일 때만 WAITING 으로
            "RESEND_REQUESTED" -> ledger.resendConfirmed(sha)
            "SKIPPED" -> move(sha, cur, SendState.SKIPPED, Reason.TOO_LARGE)
            "USER_DELETED" -> move(sha, cur, SendState.SKIPPED, Reason.USER_DELETED)   // 픽셀이 사용자 요청으로 지움
            else -> {}
        }
    }
}

/** 마지막으로 받은 픽셀 상태(LAN 또는 드라이브 경유)를 기억한다. */
class RemoteStatusStore(private val meta: MetaStore, private val clock: Clock) {
    data class Saved(val status: PixelStatus, val via: String, val at: Long)

    suspend fun save(s: PixelStatus, via: String) {
        // 더 최근 보고를 덮어쓰지 않도록 reportedAt 비교
        val cur = load(via)
        if (cur != null && cur.status.reportedAt > s.reportedAt) return
        meta.putString("pixelStatus:$via", JSONObject().put("status", s.toJson()).put("at", clock.nowMs()).toString())
    }

    suspend fun load(via: String): Saved? {
        val raw = meta.getString("pixelStatus:$via") ?: return null
        return runCatching {
            val o = JSONObject(raw)
            Saved(PixelStatus.fromJson(o.getJSONObject("status")), via, o.optLong("at"))
        }.getOrNull()
    }

    /** LAN 과 드라이브 중 더 최근 것 */
    suspend fun latest(): Saved? = listOfNotNull(load("lan"), load("drive")).maxByOrNull { it.at }
}
