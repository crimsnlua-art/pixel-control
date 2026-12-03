package com.pixelrelay.sender

import com.pixelrelay.core.Clock
import com.pixelrelay.core.CmdResultInfo
import com.pixelrelay.core.MetaStore

/** 보낸 "모두 확정" 명령 한 건의 진행 상태(화면 표시용). id == null 이면 보낸 적 없음. */
data class ConfirmAllState(val id: String?, val sentAt: Long, val hasResult: Boolean, val ok: Boolean, val msg: String)

/**
 * 사진 탭 "모두 확정"의 결과 추적(§21). 명령 id 를 기억하고, 픽셀 상태(드라이브 status.json·LAN /status)의
 * commandResults 에서 같은 id 의 결과를 찾아 저장한다. 이 폰 장부는 여기서 바꾸지 않는다.
 */
class ConfirmAllTracker(private val meta: MetaStore, private val clock: Clock) {
    companion object {
        const val KEY_ID = "confirmAllId"
        const val KEY_AT = "confirmAllAt"
        const val KEY_RESULT = "confirmAllHasResult"
        const val KEY_OK = "confirmAllOk"
        const val KEY_MSG = "confirmAllMsg"
        const val KEY_SYNC_ASKED = "confirmAllSyncAsked"
        /** 픽셀이 "대상 없음"으로 답할 때의 메시지(receiver/CommandHandler 와 같은 문구) */
        const val NO_TARGET = "대상 없음"
    }

    suspend fun started(id: String) {
        meta.putString(KEY_ID, id)
        meta.putLong(KEY_AT, clock.nowMs())
        meta.putLong(KEY_RESULT, 0)
        meta.putLong(KEY_OK, 0)
        meta.putString(KEY_MSG, "")
        meta.putLong(KEY_SYNC_ASKED, 0)
    }

    /** 명령을 보내지 못했을 때 기록을 지운다. */
    suspend fun clear() {
        meta.putString(KEY_ID, "")
        meta.putLong(KEY_RESULT, 0)
    }

    suspend fun state(): ConfirmAllState {
        val id = meta.getString(KEY_ID)?.ifEmpty { null }
        return ConfirmAllState(id, meta.getLong(KEY_AT) ?: 0L, (meta.getLong(KEY_RESULT) ?: 0L) == 1L, (meta.getLong(KEY_OK) ?: 0L) == 1L, meta.getString(KEY_MSG) ?: "")
    }

    /** 결과를 아직 못 받았고 보낸 지 [maxAgeMs] 안인가(후속 실행 예약용 — 만료되면 false) */
    suspend fun waiting(now: Long, maxAgeMs: Long): Boolean = state().let { it.id != null && !it.hasResult && now - it.sentAt < maxAgeMs }

    /** 결과를 아직 못 받은 명령이 있는가 */
    suspend fun pending(): Boolean = state().let { it.id != null && !it.hasResult }

    /** 결과 목록에서 내 명령을 찾아 저장한다. 이번에 처음 찾았으면 그 결과, 아니면 null. */
    suspend fun observe(results: List<CmdResultInfo>): CmdResultInfo? {
        val s = state()
        val id = s.id ?: return null
        if (s.hasResult) return null
        val r = results.firstOrNull { it.id == id } ?: return null
        meta.putLong(KEY_RESULT, 1)
        meta.putLong(KEY_OK, if (r.ok) 1 else 0)
        meta.putString(KEY_MSG, r.msg)
        return r
    }

    suspend fun syncAsked(): Boolean = (meta.getLong(KEY_SYNC_ASKED) ?: 0L) == 1L
    suspend fun markSyncAsked() = meta.putLong(KEY_SYNC_ASKED, 1)
}
