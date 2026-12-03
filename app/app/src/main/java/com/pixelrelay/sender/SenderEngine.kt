package com.pixelrelay.sender

import com.pixelrelay.core.Clock
import com.pixelrelay.core.DriveUse
import com.pixelrelay.core.LedgerItem
import com.pixelrelay.core.LedgerSnapshot
import com.pixelrelay.core.MetaStore
import com.pixelrelay.core.NetworkState
import com.pixelrelay.core.PixelStatus
import com.pixelrelay.core.Reason
import com.pixelrelay.core.RemoteCommand
import com.pixelrelay.core.SendState
import com.pixelrelay.core.SenderLedger
import com.pixelrelay.core.SenderSettings
import com.pixelrelay.core.db.SendEntry
import com.pixelrelay.drive.DriveApi
import com.pixelrelay.drive.DriveAuthException
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.UUID

/** 주력 폰이 픽셀에 붙는 방법(NSD 또는 마지막 IP). 비과금 와이파이가 아니거나 응답이 없으면 null. */
interface LanConnector {
    suspend fun connect(): PixelApi?
}

/** 알림 경계(안드로이드 구현 / 테스트 가짜). */
interface SenderNotifier {
    fun pixelWarning(code: String, since: Long)
    fun driveAuthNeeded()
}

object NoNotifier : SenderNotifier {
    override fun pixelWarning(code: String, since: Long) {}
    override fun driveAuthNeeded() {}
}

data class EngineReport(
    val scan: ScanReport,
    val sentFiles: Int,
    val lanReachable: Boolean,
    /** 아직 보낼 게 남아 바로 다음 워커를 예약해야 하는가 */
    val moreWork: Boolean,
    /** 안정 조건 때문에 곧(약 70초 뒤) 다시 봐야 하는가 */
    val recheckSoon: Boolean,
    /** 모두 확정 결과나 요청한 스냅숏을 기다리는 중이라 곧(약 1분 뒤) 한 번 더 봐야 하는가(1시간이 지나면 멈춘다) */
    val followUpSoon: Boolean = false,
)

/**
 * 워커 1회분 일: 발견 -> (LAN 이면 장부·상태 맞춤) -> 경로 판단 -> 전송.
 * 포그라운드 서비스 없이 최대 약 5분 분량만 보내고 끝난다(설계서 4절).
 */
class SenderEngine(
    private val scanner: MediaScanner,
    private val source: MediaSource,
    private val ledger: SenderLedger,
    private val meta: MetaStore,
    private val clock: Clock,
    private val network: NetworkState,
    private val drive: DriveApi,
    private val lan: LanConnector,
    private val lanSender: LanSender,
    private val driveSender: DriveSender,
    private val settings: () -> SenderSettings,
    private val usage: DailyUsage,
    private val registrar: DrainRegistrar,
    private val sync: LedgerSync,
    private val statusStore: RemoteStatusStore,
    private val notifier: SenderNotifier = NoNotifier,
    private val budgetMs: Long = 5 * 60_000L,
    /** 다시 보내기 명령 재시도용(없으면 재시도 안 함) */
    private val commands: SenderCommands? = null,
    /** 무료 확인 시험을 한 걸음 진행시키는 훅(없으면 안 함) */
    private val trialStep: (suspend () -> Unit)? = null,
    /** 구글 드라이브를 쓰는가(연결 안 함을 고르면 false: 드라이브 경로·드라이브 경고를 쓰지 않는다) */
    private val driveEnabled: suspend () -> Boolean = { true },
) {
    companion object {
        /** 프로세스 전역: 전송 엔진 실행은 한 번에 하나(§15). 여러 워커가 같은 장부를 동시에 처리하지 않는다. */
        private val RUN_MUTEX = kotlinx.coroutines.sync.Mutex()
        const val KEY_DRIVE_AUTH = "driveAuthProblem"
        const val KEY_DRIVE_STATUS_AT = "driveStatusAt"
        const val KEY_NOTIFIED = "notifiedWarnings"
        /** 해시 예산 때문에 아직 못 본 기존 파일 수(홈 화면 진행 표시용) */
        const val KEY_SCAN_PENDING = "scanPendingHash"
        /** 픽셀 공간 부족 거절 뒤 이 시간 뒤에 다시 시도 */
        const val PIXEL_SPACE_RETRY_MS = 10 * 60_000L
        const val DRIVE_STATUS_EVERY_MS = 5 * 60_000L
        const val RESEND_RETRY_MS = 5 * 60_000L

        /** 마지막으로 파일을 하나 이상 보낸 시각(홈 "마지막 보냄") */
        const val KEY_LAST_SENT_AT = "lastSentOkAt"
        /** 전체 동기화 요청(§21) 기록: 마지막 요청 시각, 요청 때 보던 스냅숏 시각, 마지막으로 반영한 스냅숏 시각(픽셀 시계), 반영한 때(이 폰 시계) */
        const val KEY_SYNC_REQ_AT = "syncReqAt"
        /** 스냅숏을 기다리기 시작한 최초 시각(재요청해도 안 바뀐다 — 후속 작업 1시간 만료 기준) */
        const val KEY_SYNC_WAIT_SINCE = "syncWaitSince"
        const val KEY_SYNC_REQ_SEEN = "syncReqSeenSnap"
        const val KEY_SNAP_SEEN = LedgerSync.KEY_SNAP_SEEN
        const val KEY_SNAP_APPLIED_AT = LedgerSync.KEY_SNAP_APPLIED_AT
        /** 전체 동기화 요청 최소 간격 */
        const val SYNC_REQ_MIN_MS = 30 * 60_000L
        /** 원인 불명 항목이 남아 있을 때만 하는 재확인 주기 */
        const val UNKNOWN_RESYNC_MS = 6 * 3_600_000L
        /** 모두 확정 결과를 기다리는 동안 상태 확인 간격 */
        const val CONFIRM_POLL_MS = 60_000L
        /** 결과·스냅숏을 기다리며 후속 실행을 예약하는 최대 시간 */
        const val FOLLOWUP_MAX_MS = 60 * 60_000L
    }

    private val confirmAll = ConfirmAllTracker(meta, clock)

    suspend fun runOnce(forceNow: Boolean = false): EngineReport =
        RUN_MUTEX.withLock { runLocked(forceNow) }

    private suspend fun runLocked(forceNow: Boolean): EngineReport {
        val deadline = clock.nowMs() + budgetMs
        usage.releaseStale()   // 이전 실행이 끊겨 정산 못 한 예약을 해제(엔진은 한 번에 하나라 지금은 진행 중인 예약이 없다)
        val scan = scanner.scan()
        meta.putLong(KEY_SCAN_PENDING, scan.pendingHash.toLong())
        val driveOn = driveEnabled()
        if (!driveOn) {
            // 드라이브 연결 안 함으로 바뀐 경우: 끝나지 않은 드라이브 업로드는 세션을 버리고 대기로 되돌려 LAN 으로 보낸다.
            // 이미 IN_DRIVE 인 항목은 중복 전송을 막으려고 그대로 두고 홈에 사유를 보여 준다.
            for (u in ledger.unfinished()) {
                if (u.stateEnum == SendState.UPLOADING_DRIVE) {
                    ledger.tryTransition(u.sha, SendState.WAITING, Reason.NETWORK) {
                        it.copy(driveSessionUri = null, driveOffset = 0, route = null, nextAttemptAt = 0)
                    }
                }
            }
        }
        val net = network.snapshot()

        // LAN: 비과금 와이파이 + 서명된 /status 성공
        var api: PixelApi? = null
        if (net.connected && net.unmeteredWifi) {
            api = try { lan.connect() } catch (e: Exception) { null }
        }
        if (api != null) {
            try {
                val st = api.status()
                statusStore.save(st, "lan")
                observeCommandResults(st)
                handleWarnings(st, driveOn)
                sync.syncViaLan(api)
            } catch (e: Exception) {
                api = null
            }
        }
        // 다시 보내기 명령 재시도(영속): 픽셀이 RESEND_REQUESTED 로 확인해 줄 때까지 RESEND_PENDING 유지
        val lanApi = api
        if (retryResends() && lanApi != null) runCatching { sync.syncViaLan(lanApi) }
        var lanOk = api != null
        val lanWasOk = lanOk

        // 드라이브 쪽 상태 보고(5분에 한 번 이하)
        if (net.connected && driveOn) syncDriveStatusIfDue(lanOk = lanWasOk)

        // 전송
        val settingsNow = settings()
        val sendable = ledger.sendable().filter { !it.sha.startsWith("m") }
        // "지금 보내기"(forceNow)는 시작 때 자동 보내기 설정과 무관하게 대기 전부를 직접 보낸 것으로 기록한다(실행 중 자동을 꺼도 이어 보냄)
        val manualSet = ManualSendSet(meta)
        val open = ledger.unfinished().map { it.sha }.filter { !it.startsWith("m") }.toSet()
        if (forceNow) manualSet.add(open)
        manualSet.prune(open)
        val entries = if (settingsNow.autoSend) sendable else {
            val manual = manualSet.all()
            sendable.filter { it.sha in manual }
        }
        var driveQueue: Long? = null
        var driveRemaining: Long? = null
        var driveInfoTried = false
        var driveBlocked = false
        var sent = 0
        var more = false
        if (scan.pendingHash > scan.deferredLarge) more = true   // 기존 파일 해시가 남았으면 바로 다음 워커로 이어 한다
        // 픽셀이 공간 부족으로 거절한 가장 작은 크기: 이번 회차에는 이보다 큰 파일을 LAN 으로 시도하지 않는다
        var pixelFullAt = Long.MAX_VALUE

        for (e in entries) {
            if (clock.nowMs() > deadline) { more = true; break }

            if (!driveInfoTried && !lanOk && net.connected && driveOn) {
                driveInfoTried = true
                try {
                    driveQueue = drive.listQueue().sumOf { it.size }
                    driveRemaining = drive.about().remaining
                    meta.putLong(KEY_DRIVE_AUTH, 0)
                } catch (ex: DriveAuthException) {
                    driveBlocked = true
                    meta.putLong(KEY_DRIVE_AUTH, 1)
                    notifier.driveAuthNeeded()
                } catch (ex: Exception) {
                    // 일시 오류: 용량 정보 없이 진행(전송 시점에 다시 오류가 나면 그때 처리)
                }
            }

            // 파일마다 시작 직전에 최신 설정을 다시 본다: 실행 중 자동 보내기를 껐거나(수동 승인 없음) 그새 보내지 않기 등으로 상태가 바뀌었으면 건너뛴다
            if (!mayStart(e)) continue
            val route = RoutePlanner.decide(
                PlanInput(e, net, lanOk, settingsNow, usage.today(), driveQueue, driveRemaining, forceNow),
            )
            if (e.stateEnum == SendState.SENDING_LAN && route != Route.Lan) {
                // LAN 이 끊김 -> 대기로 돌아가 다시 고른다(offset 은 픽셀이 기억)
                ledger.tryTransition(e.sha, SendState.WAITING, Reason.NETWORK)
            }
            // 한 파일의 오류가 나머지 파일을 막지 않도록 파일별로 감싼다(§15)
            try {
                when (route) {
                    Route.NothingToSend -> {}
                    is Route.Wait -> {
                        ledger.wait(e.sha, route.reason)
                        if (route.registerDrain) autoDrain()
                    }
                    Route.Lan -> {
                        if (e.size >= pixelFullAt) { ledger.wait(e.sha, Reason.PIXEL_SPACE, PIXEL_SPACE_RETRY_MS); continue }
                        if (recheck(e)) continue
                        val r = lanSender.send(e, api!!, deadline)
                        if (r is SendResult.NoSpace && !r.permanent) pixelFullAt = minOf(pixelFullAt, e.size)
                        if (handleLan(e, r)) sent++
                        if (r is SendResult.Partial) more = true
                        if (r is SendResult.Network) { api = null; lanOk = false }
                    }
                    Route.Drive -> {
                        if (!driveOn) continue   // 드라이브 연결 안 함: 집 와이파이(LAN)에서만 보낸다
                        if (driveBlocked) { ledger.wait(e.sha, Reason.PERMISSION); continue }
                        if (recheck(e)) continue
                        // 하루 사용량: 보내기 전에 별도 예약으로 잡고, 끝나면(취소돼도) 실제 바이트로 정산(§15)
                        val reserve = if (net.metered) maxOf(0L, e.size - e.driveOffset) else 0L
                        if (reserve > 0) usage.reserve(reserve)
                        var actual = 0L
                        try {
                            val r = driveSender.send(e, deadline)
                            actual = bytesOf(r)
                            if (handleDrive(e, r)) sent++
                            if (r is DriveSendResult.Partial) more = true
                            if (r is DriveSendResult.Auth) driveBlocked = true
                        } finally {
                            if (reserve > 0) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { usage.settle(reserve, actual) }
                        }
                    }
                }
            } catch (ex: kotlinx.coroutines.CancellationException) {
                throw ex
            } catch (ex: Exception) {
                ledger.recordFailure(e.sha, "예외: ${FailureText.korean(ex)}")
            }
        }
        if (sent > 0) meta.putLong(KEY_LAST_SENT_AT, clock.nowMs())
        // 한가한 실행(보낸 것도 남은 일도 없음)이면 미뤄 둔 큰 파일을 끝까지 해시한다. 등록되면 바로 다음 워커가 보낸다.
        if (scan.deferredLarge > 0 && !more) {
            if (sent == 0) {
                val r = scanner.scan(allowLong = true, deadlineMs = deadline)
                if (r.registered > 0) more = true
            } else {
                more = true   // 이번에 보냈으면(진행 있음) 다음 실행은 한가할 것이므로 이어서 끝까지 해시
            }
        }
        try { trialStep?.invoke() } catch (ex: kotlinx.coroutines.CancellationException) { throw ex } catch (ex: Exception) { /* 시험은 전송을 막지 않는다 */ }
        val followUp = try { waitingForPixelReply(clock.nowMs()) } catch (ex: kotlinx.coroutines.CancellationException) { throw ex } catch (ex: Exception) { false }
        return EngineReport(scan, sent, lanWasOk, more, scan.recheckSoon, followUp)
    }

    private suspend fun mayStart(e: SendEntry): Boolean {
        val cur = ledger.get(e.sha) ?: return false
        if (cur.stateEnum !in setOf(SendState.WAITING, SendState.SENDING_LAN, SendState.UPLOADING_DRIVE)) return false
        if (settings().autoSend) return true
        return e.sha in ManualSendSet(meta).all()
    }

    private suspend fun handleLan(e: SendEntry, r: SendResult): Boolean {
        when (r) {
            SendResult.Aborted -> {}
            is SendResult.Done -> { ledger.tryTransition(e.sha, SendState.RECEIVED); return true }
            is SendResult.Partial -> {}
            is SendResult.Network -> ledger.wait(e.sha, Reason.NETWORK, 30_000)
            is SendResult.NoSpace ->
                if (r.permanent) ledger.tryTransition(e.sha, SendState.SKIPPED, Reason.TOO_LARGE)
                else ledger.wait(e.sha, Reason.PIXEL_SPACE, PIXEL_SPACE_RETRY_MS)
            SendResult.Busy -> ledger.wait(e.sha, Reason.NETWORK, 60_000)
            SendResult.ResendNotYet -> ledger.tryTransition(e.sha, SendState.RESEND_PENDING) { it.copy(nextAttemptAt = 0) }
            SendResult.Hot -> ledger.wait(e.sha, Reason.NETWORK, 5 * 60_000L)
            SendResult.OriginalGone -> ledger.tryTransition(e.sha, SendState.SKIPPED, Reason.ORIGINAL_MISSING)
            is SendResult.Failed -> ledger.recordFailure(e.sha, r.why)
        }
        return false
    }

    private fun bytesOf(r: DriveSendResult): Long = when (r) {
        is DriveSendResult.Done -> r.bytes
        is DriveSendResult.Partial -> r.bytes
        is DriveSendResult.Network -> r.bytes
        is DriveSendResult.Retry -> r.bytes
        is DriveSendResult.Failed -> r.bytes
        else -> 0L
    }

    /**
     * 전송 직전 재검사(§15): 미디어가 기록 중이거나 크기·수정 시각이 등록 때와 다르면 보내지 않는다.
     * 기록 중이면 대기, 내용이 바뀌었으면 옛 항목을 SKIPPED(원본변경)로 두고 안정되면 새 sha 로 다시 등록된다.
     * @return 이번 회차에 이 항목을 보내지 않아야 하면 true
     */
    private suspend fun recheck(e: SendEntry): Boolean {
        val m = source.stat(e.mediaId) ?: return false   // 사라졌으면 전송 단계가 원본없음으로 처리
        if (m.isPending) {
            ledger.wait(e.sha, Reason.RECORDING, 60_000)
            return true
        }
        var changed = m.size != e.size || (e.dateModifiedSec != 0L && m.dateModifiedSec != e.dateModifiedSec)
        if (!changed && e.dateModifiedSec == 0L) {
            // 수정 시각 기준이 없는 행: 통과시키지 않고 해시를 다시 확인한다(같으면 기준 시각을 채워 다음부터는 빠르게)
            val ins = source.openOriginal(e.uri) ?: return false
            val h = ins.use { com.pixelrelay.core.Hashing.sha256Hex(it) }
            if (h != e.sha) changed = true
            else ledger.patch(e.sha) { it.copy(dateModifiedSec = m.dateModifiedSec) }
        }
        if (changed) {
            ledger.tryTransition(e.sha, SendState.SKIPPED, Reason.ORIGINAL_CHANGED)
            ledger.putSeen(com.pixelrelay.core.db.SeenMedia(e.mediaId, m.size, m.dateModifiedSec, clock.nowMs(), null))
            return true
        }
        return false
    }

    private suspend fun handleDrive(e: SendEntry, r: DriveSendResult): Boolean {
        try { return handleDriveInner(e, r) } finally {
            // 선점만 하고 세션을 못 만든 채 끝났으면 대기로 돌려 LAN 도 다시 고를 수 있게 한다(드라이브 경로 고정 방지)
            if (r !is DriveSendResult.Done && r !is DriveSendResult.Partial) {
                val cur = ledger.get(e.sha)
                if (cur != null && cur.stateEnum == SendState.UPLOADING_DRIVE && cur.driveSessionUri == null) ledger.tryTransition(e.sha, SendState.WAITING, cur.reason ?: Reason.NETWORK)
            }
        }
    }

    private suspend fun handleDriveInner(e: SendEntry, r: DriveSendResult): Boolean {
        when (r) {
            DriveSendResult.Aborted -> {}
            is DriveSendResult.Done -> return true
            is DriveSendResult.Partial -> {}
            is DriveSendResult.Retry -> ledger.wait(e.sha, Reason.NETWORK, 5 * 60_000L)
            is DriveSendResult.Network -> ledger.wait(e.sha, Reason.NETWORK, 30_000)
            DriveSendResult.Auth -> {
                meta.putLong(KEY_DRIVE_AUTH, 1)
                notifier.driveAuthNeeded()
                ledger.wait(e.sha, Reason.PERMISSION)
            }
            DriveSendResult.OriginalGone -> ledger.tryTransition(e.sha, SendState.SKIPPED, Reason.ORIGINAL_MISSING)
            is DriveSendResult.Failed -> ledger.recordFailure(e.sha, r.why)
        }
        return false
    }

    /** RESEND_PENDING 항목의 resendVanished 명령을 (아직 확인 안 됐으면) 5분마다 다시 보낸다. 명령을 보냈으면 true. */
    private suspend fun retryResends(): Boolean {
        val c = commands ?: return false
        var any = false
        val now = clock.nowMs()
        for (e in ledger.pendingResends()) {
            if (e.nextAttemptAt > now) continue
            val id = e.resendCommandId ?: continue
            try {
                c.send(RemoteCommand(RemoteCommand.RESEND_VANISHED, sha = e.sha, id = id))
                any = true
            } catch (ex: kotlinx.coroutines.CancellationException) {
                throw ex
            } catch (ex: Exception) {
                // 실패해도 상태는 RESEND_PENDING 그대로: 다음 회차에 같은 commandId 로 다시 시도
            }
            ledger.patch(e.sha) { it.copy(nextAttemptAt = now + RESEND_RETRY_MS) }
        }
        return any
    }

    private suspend fun autoDrain() {
        registrar.registerOnce {
            val id = UUID.randomUUID().toString()
            drive.createCommand(id, RemoteCommand(RemoteCommand.DRAIN_NOW, id = id).toJson().toString())
        }
    }

    /** 요청한 스냅숏이 아직 안 왔는가(요청 뒤 [maxAgeMs] 안, 반영한 스냅숏이 요청 때와 같을 때) */
    private suspend fun snapshotOutstanding(now: Long, maxAgeMs: Long): Boolean {
        val since = meta.getLong(KEY_SYNC_WAIT_SINCE) ?: 0L
        val seen = meta.getLong(KEY_SNAP_SEEN) ?: 0L
        return since > 0 && seen == (meta.getLong(KEY_SYNC_REQ_SEEN) ?: 0L) && now - since < maxAgeMs
    }

    /** 모두 확정 결과 또는 요청한 스냅숏을 기다리는 중인가. 완료·실패(결과 도착)·만료(1시간)에서 false 가 된다. */
    suspend fun waitingForPixelReply(now: Long): Boolean =
        confirmAll.waiting(now, FOLLOWUP_MAX_MS) || snapshotOutstanding(now, FOLLOWUP_MAX_MS)

    /** 전체 동기화 요청을 보낸다. 성공하면 요청 시각을 기록한다. */
    private suspend fun requestFullSync(): Boolean {
        val c = commands ?: return false
        return try {
            c.send(RemoteCommand(RemoteCommand.SYNC_LEDGER))
            val now = clock.nowMs()
            val seen = meta.getLong(KEY_SNAP_SEEN) ?: 0L
            // 같은 스냅숏을 계속 기다리는 중이면 최초 대기 시작 시각을 유지하고, 마지막 요청 시각만 갱신한다
            val waiting = (meta.getLong(KEY_SYNC_WAIT_SINCE) ?: 0L) > 0 && seen == (meta.getLong(KEY_SYNC_REQ_SEEN) ?: 0L)
            if (!waiting) meta.putLong(KEY_SYNC_WAIT_SINCE, now)
            meta.putLong(KEY_SYNC_REQ_AT, now)
            meta.putLong(KEY_SYNC_REQ_SEEN, seen)
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /** 모두 확정 결과를 찾는다. 픽셀이 "대상 없음"이라 답하면 전체 동기화를 바로 요청한다(§21). */
    private suspend fun observeCommandResults(st: PixelStatus) {
        val r = confirmAll.observe(st.commandResults) ?: return
        if (!r.ok && r.msg == ConfirmAllTracker.NO_TARGET && !confirmAll.syncAsked()) {
            if (requestFullSync()) confirmAll.markSyncAsked()
        }
    }

    /**
     * 드라이브 status.json 을 읽어 상태 + 변화 목록을 반영한다.
     * 최근 500건 변화로 빈틈을 못 메우는데 LAN 도 안 되면 픽셀이 올려 둔 장부 전체 스냅숏(ledger.json)으로 메우고,
     * 필요하면 픽셀에 전체 동기화를 요청한다(§21).
     */
    suspend fun syncDriveStatusIfDue(force: Boolean = false, lanOk: Boolean = false) {
        val now = clock.nowMs()
        val last = meta.getLong(KEY_DRIVE_STATUS_AT) ?: 0L
        val interval = if (confirmAll.pending()) CONFIRM_POLL_MS else DRIVE_STATUS_EVERY_MS
        if (!force && now - last < interval) return
        meta.putLong(KEY_DRIVE_STATUS_AT, now)
        try {
            val raw = drive.getStatus() ?: return
            val o = JSONObject(raw)
            val st = PixelStatus.fromJson(o)
            statusStore.save(st, "drive")
            val arr = o.optJSONArray("changes")
            val items = if (arr != null) (0 until arr.length()).map { LedgerItem.fromJson(arr.getJSONObject(it)) } else emptyList()

            // 스냅숏: LAN 이 안 되고, 빈틈이 있거나 요청한 스냅숏을 기다리는 중일 때만 읽는다
            var snap: LedgerSnapshot? = null
            if (!lanOk) {
                val seen = meta.getLong(KEY_SNAP_SEEN) ?: 0L
                val outstanding = snapshotOutstanding(now, UNKNOWN_RESYNC_MS)
                if (sync.needsFull() || outstanding || !sync.covers(items, st.seq)) {
                    val s = drive.getLedgerSnapshot()?.let { r -> runCatching { LedgerSnapshot.fromJson(JSONObject(r)) }.getOrNull() }
                    // 반영 완료 표시(스냅숏 시각·반영한 때)는 applyDriveDoc 가 장부 반영과 같은 트랜잭션에서 남긴다
                    if (s != null && s.at != seen) snap = s
                }
            }
            val complete = sync.applyDriveDoc(snap, items, st.seq, now)
            if (complete) {
                // 스냅숏 반영 성공: 대기 표시를 정리한다. 아직 못 따라잡았으면(needsFull) 요청 간격(30분)은 유지해 재요청이 몰리지 않게 한다.
                meta.putLong(KEY_SYNC_WAIT_SINCE, 0)
                if (!sync.needsFull()) meta.putLong(KEY_SYNC_REQ_AT, 0)
            }
            observeCommandResults(st)

            // 아직 빈틈이 있거나(또는 원인 불명이 남았는데 오래 확인 못 했으면) 전체 동기화 요청(최소 30분 간격)
            if (!lanOk) {
                val unknown = ledger.all().count { it.stateEnum == SendState.VANISHED_UNKNOWN }
                val appliedAt = meta.getLong(KEY_SNAP_APPLIED_AT) ?: 0L
                val need = sync.needsFull() || (unknown > 0 && now - appliedAt > UNKNOWN_RESYNC_MS)
                val reqAt = meta.getLong(KEY_SYNC_REQ_AT) ?: 0L
                if (need && now - reqAt >= SYNC_REQ_MIN_MS) requestFullSync()
            }
            handleWarnings(st, driveEnabled())
            meta.putLong(KEY_DRIVE_AUTH, 0)
        } catch (e: DriveAuthException) {
            meta.putLong(KEY_DRIVE_AUTH, 1)
            notifier.driveAuthNeeded()
        } catch (e: Exception) {
            // 상태 읽기는 실패해도 전송을 막지 않는다
        }
    }

    /** 새 경고(코드+시작 시각)만 알림으로 띄운다. */
    private suspend fun handleWarnings(st: PixelStatus, driveOn: Boolean = true) {
        val warnings = DriveUse.visibleWarnings(st.warnings, driveOn)
        val seen = (meta.getString(KEY_NOTIFIED) ?: "").split('|').filter { it.isNotEmpty() }.toMutableSet()
        var changed = false
        val current = warnings.map { "${it.code}@${it.since}" }.toSet()
        for (w in warnings) {
            val k = "${w.code}@${w.since}"
            if (seen.add(k)) { notifier.pixelWarning(w.code, w.since); changed = true }
        }
        // 없어진 경고는 기억에서 지워 다시 생기면 새로 알린다
        if (seen.retainAll(current)) changed = true
        if (changed) meta.putString(KEY_NOTIFIED, seen.joinToString("|"))
    }
}

/** 주력 폰 -> 픽셀 명령 보내기: LAN 이 되면 LAN, 아니면 드라이브 commands/ (설계서 7절). */
class SenderCommands(
    private val lan: LanConnector,
    private val drive: DriveApi,
    private val network: NetworkState,
    /** 구글 드라이브를 쓰는가. 안 쓰면 LAN 이 안 될 때 드라이브 명령 파일로 돌리지 않고 실패로 알린다. */
    private val driveEnabled: suspend () -> Boolean = { true },
) {
    suspend fun send(cmd0: RemoteCommand): String {
        // 모든 명령에 commandId 를 붙인다(파괴적 명령은 픽셀이 한 번만 처리)
        val cmd = if (cmd0.id.isNullOrBlank()) cmd0.copy(id = UUID.randomUUID().toString()) else cmd0
        val net = network.snapshot()
        if (net.unmeteredWifi) {
            val api = try { lan.connect() } catch (e: Exception) { null }
            if (api != null) {
                try { if (api.command(cmd)) return "LAN" } catch (e: Exception) { /* 드라이브로 */ }
            }
        }
        if (!driveEnabled()) throw IllegalStateException("구글 드라이브 연결 안 함: 집 와이파이에서 픽셀에 연결될 때만 명령을 보낼 수 있습니다")
        drive.createCommand(cmd.id!!, cmd.toJson().toString())
        return "드라이브"
    }
}
