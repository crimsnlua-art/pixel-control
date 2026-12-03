package com.pixelrelay.receiver

import com.pixelrelay.charge.WarningBook
import com.pixelrelay.core.CleanupKeys
import com.pixelrelay.core.Clock
import com.pixelrelay.core.GB
import com.pixelrelay.core.LedgerSnapshot
import com.pixelrelay.core.SnapItem
import com.pixelrelay.core.MetaStore
import com.pixelrelay.core.PixelStatus
import com.pixelrelay.core.Proto
import com.pixelrelay.core.ReceiverConfig
import com.pixelrelay.core.ReceiverLedger
import com.pixelrelay.core.RecvState
import com.pixelrelay.core.RemoteCommand
import com.pixelrelay.core.StatusCounts
import com.pixelrelay.core.WarnCode
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** 기기 상태 읽기 경계(배터리·온도). */
interface DeviceProbe {
    fun batteryPct(): Int
    fun charging(): Boolean
    fun tempC(): Double
}

/** 받기 설정을 장부 옆 키-값 저장소에 JSON 으로 보관한다. */
class ReceiverConfigStore(private val meta: MetaStore) {
    suspend fun get(): ReceiverConfig =
        meta.getString("receiverConfig")?.let { runCatching { ReceiverConfig.fromJson(JSONObject(it)) }.getOrNull() } ?: ReceiverConfig()

    suspend fun set(c: ReceiverConfig) = meta.putString("receiverConfig", c.toJson().toString())
}

/** 상태 객체(/status · status.json 공통)를 만든다 (설계서 9절). */
class StatusBuilder(
    private val ledger: ReceiverLedger,
    private val sink: MediaSink,
    private val probe: DeviceProbe,
    private val clock: Clock,
    private val config: suspend () -> ReceiverConfig,
    private val chargeWarnings: () -> Set<String>,
    private val driveAuthProblem: () -> Boolean,
    private val appVersion: String,
    private val warningBook: WarningBook,
    /** 접근성 서비스(자동 공간 확보)가 켜져 있는가 */
    private val accessibilityOn: () -> Boolean = { true },
) {
    companion object {
        const val STALL_MS = 6 * 3_600_000L
        const val LOW_SPACE = 4 * GB
    }

    suspend fun build(): PixelStatus {
        val now = clock.nowMs()
        val c = ledger.counts()
        val free = sink.freeBytes()
        val lastActivity = ledger.lastPhotosActivity()
        val active = LinkedHashSet<String>(chargeWarnings())
        if (free < LOW_SPACE) active += WarnCode.LOW_SPACE
        if (c.published > 0) {
            val oldest = ledger.oldestPublished() ?: now
            if (now - maxOf(lastActivity, oldest) >= STALL_MS) active += WarnCode.PHOTOS_STALLED
        }
        if (driveAuthProblem()) active += WarnCode.DRIVE_AUTH
        return PixelStatus(
            freeBytes = free,
            batteryPct = probe.batteryPct(),
            charging = probe.charging(),
            tempC = probe.tempC(),
            counts = StatusCounts(c.published, c.confirmed, c.vanished, c.failed),
            lastPhotosActivityAt = lastActivity,
            config = config(),
            warnings = warningBook.update(active),
            seq = ledger.maxSeq(),
            appVersion = appVersion,
            reportedAt = now,
            trialDoneAt = ledger.getLong(com.pixelrelay.core.TrialSignals.KEY_PHOTOS_DONE) ?: 0L,
            cleanupOpenedAt = ledger.getLong(PhotosConfirmer.KEY_BUTTON_AT) ?: 0L,
            cleanupResult = ledger.getString(CleanupKeys.RESULT) ?: "",
            cleanupResultAt = ledger.getLong(CleanupKeys.RESULT_AT) ?: 0L,
            accessibilityOn = accessibilityOn(),
            cleanupOpenVia = ledger.getString(CleanupKeys.OPEN_VIA) ?: "",
        )
    }

    /** status.json: 상태 + 최근 500건 변화 목록 + 최근 명령 결과. */
    suspend fun buildDriveDoc(commandResults: JSONArray): JSONObject {
        val s = build()
        val max = ledger.maxSeq()
        val ch = ledger.changesSince(maxOf(0L, max - 500), 500)
        return s.toJson()
            .put("changes", JSONArray().also { a -> ch.forEach { a.put(JSONObject().put("sha", it.sha).put("state", it.state).put("at", it.at).put("seq", it.seq)) } })
            .put("commandResults", commandResults)
    }
}

/** 장부 전체 스냅숏을 만들어 드라이브(ledger.json)에 올린다. */
class LedgerSnapshotWriter(
    private val ledger: ReceiverLedger,
    private val drive: com.pixelrelay.drive.DriveApi,
    private val clock: Clock,
) {
    suspend fun build(): LedgerSnapshot = ledger.inTransaction {
        val max = ledger.maxSeq()   // 항목보다 먼저 잰다: 항목은 이 시점 이후 상태일 수 있다(더 새로운 쪽)
        LedgerSnapshot(max, clock.nowMs(), ledger.all().map { SnapItem(it.sha, it.state, it.seq) })
    }

    suspend fun publish() = drive.putLedgerSnapshot(build().toJson().toString())

    private val running = kotlinx.coroutines.sync.Mutex()
    private val dirty = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 동시에 하나만 올린다. 올리는 중에 또 요청이 오면 합쳐서, 끝난 뒤 최신 장부로 한 번만 더 올린다.
     * 올리기가 실패하면 예외를 그대로 던진다(보내는 폰이 나중에 다시 요청한다).
     */
    suspend fun publishCoalesced() {
        dirty.set(true)
        while (dirty.get()) {
            if (!running.tryLock()) return   // 올리는 쪽이 dirty 를 보고 이어서 처리한다
            try {
                while (dirty.getAndSet(false)) publish()
            } finally {
                running.unlock()
            }
        }
    }
}

/** shas: 일괄 처리 명령이 실제로 바꾼 항목(커밋 뒤 드라이브 사본 정리에 쓴다). */
data class CommandResult(val ok: Boolean, val message: String, val shas: List<String> = emptyList())

/** 받는 쪽 명령 처리 (설계서 7절). 원격 명령은 LAN /command 와 드라이브 commands/ 두 경로로 온다. */
class CommandHandler(
    private val ledger: ReceiverLedger,
    private val configStore: ReceiverConfigStore,
    private val confirmer: PhotosConfirmer,
    private val clock: Clock,
    /** 수신 루프를 바로 깨우는 콜백 */
    private val wake: () -> Unit = {},
    /** FREE_UP_SPACE 처리(자동 공간 확보 시작). 없으면 이 명령은 실패로 답한다. 바로 돌려주고 실제 일은 뒤에서 한다. */
    private val freeUp: (suspend () -> CommandResult)? = null,
    /** 장부 전체 스냅숏을 드라이브에 올리라는 요청(실제 업로드는 뒤에서 하고 바로 돌아온다). 없으면 SYNC_LEDGER 는 실패로 답한다. */
    private val snapshot: (() -> Unit)? = null,
    /** deleteReceived 가 파일을 지울 때 쓰는 저장소. 없으면 이 명령은 실패로 답한다. */
    private val sink: MediaSink? = null,
) {
    companion object {
        const val KEY_CMD_IDS = "processedCommandIds"
        /** 사용자 삭제 시점에 장부에 있던 드라이브 사본 ID(콤마 구분): meta 키 접두어 + sha */
        const val DEL_COPIES = "delCopies:"
        const val ID_KEEP_MS = 7 * 24 * 3_600_000L
    }

    private val idMutex = kotlinx.coroutines.sync.Mutex()

    /** commandId 를 7일 보관하며 한 번만 허용한다(LAN·드라이브 명령 공통). 이미 썼으면 false. 호출자 트랜잭션 안에서 실행된다. */
    private suspend fun consumeCommandId(id: String): Boolean {
        val now = clock.nowMs()
        val o = ledger.getString(KEY_CMD_IDS)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        val keys = o.keys().asSequence().toList()
        for (k in keys) if (now - o.optLong(k) > ID_KEEP_MS) o.remove(k)
        if (o.has(id)) return false
        o.put(id, now)
        ledger.putString(KEY_CMD_IDS, o.toString())
        return true
    }

    private class Rollback(val result: CommandResult) : RuntimeException(null, null, false, false)

    /**
     * 파괴적 명령: commandId 기록과 상태 전이를 한 DB 트랜잭션으로 묶는다(§15).
     * 처리되지 않은 명령(실패 결과·예외)은 commandId 도 남지 않는다. 드라이브 삭제 같은 외부 동작은 커밋 뒤에 하며,
     * 실패해도 PHOTOS_CONFIRMED 상태를 보고 정리하는 기존 구조(Cleaner.cleanAllConfirmed)가 다시 시도한다.
     */
    suspend fun handle(cmd: RemoteCommand, remote: Boolean): CommandResult {
        if (cmd.type == RemoteCommand.FREE_UP_SPACE) return handleFreeUp(cmd)
        if (cmd.type == RemoteCommand.SYNC_LEDGER) return handleSyncLedger(cmd)
        if (cmd.type == RemoteCommand.DELETE_RECEIVED) return handleDeleteReceived(cmd)
        if (cmd.type !in RemoteCommand.DESTRUCTIVE) return dispatch(cmd, remote)
        val id = cmd.id
        if (id.isNullOrBlank()) return CommandResult(false, "commandId 필요")
        val r = idMutex.withLock {
            try {
                ledger.inTransaction {
                    if (!consumeCommandId(id)) throw Rollback(CommandResult(false, "이미 처리한 commandId"))
                    val res = dispatch(cmd, remote)
                    if (!res.ok) throw Rollback(res)
                    res
                }
            } catch (rb: Rollback) {
                rb.result
            }
        }
        if (r.ok && cmd.type == RemoteCommand.CONFIRM_VANISHED) {
            cmd.sha?.let { runCatching { confirmer.cleanAfterConfirm(it) } }
        }
        if (r.ok && cmd.type == RemoteCommand.CONFIRM_ALL_VANISHED) {
            // 항목마다 단건 확정과 같은 뒤처리(커밋 뒤 드라이브 사본 정리). 하나가 실패해도 나머지는 계속하고, 실패분은 cleanAllConfirmed 가 다시 시도한다.
            for (sha in r.shas) runCatching { confirmer.cleanAfterConfirm(sha) }
        }
        // 모두 확정을 처리했으면(대상 없음 포함) 장부 전체를 드라이브에 올려, 집 밖 폰이 빈틈 없이 따라오게 한다.
        if (cmd.type == RemoteCommand.CONFIRM_ALL_VANISHED && r.message != "이미 처리한 commandId") runCatching { snapshot?.invoke() }
        return r
    }

    /** 공간 확보 명령: 파괴적 목록에는 없지만 commandId 는 필수이고 한 번만 처리한다. 실제 실행은 커밋(commandId 기록) 뒤에 한다. */
    private suspend fun handleFreeUp(cmd: RemoteCommand): CommandResult {
        val id = cmd.id
        if (id.isNullOrBlank()) return CommandResult(false, "commandId 필요")
        val fresh = idMutex.withLock { ledger.inTransaction { consumeCommandId(id) } }
        if (!fresh) return CommandResult(false, "이미 처리한 commandId")
        val f = freeUp ?: return CommandResult(false, "공간 확보 기능 없음")
        return try { f() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { CommandResult(false, "공간 확보 시작 실패: ${e.message}") }
    }

    /** 전체 동기화 요청: commandId 필수·7일 보관·1회 처리(공간 확보 명령과 같은 방식). 업로드는 snapshot 콜백이 합쳐서 처리한다. */
    private suspend fun handleSyncLedger(cmd: RemoteCommand): CommandResult {
        val id = cmd.id
        if (id.isNullOrBlank()) return CommandResult(false, "commandId 필요")
        val fresh = idMutex.withLock { ledger.inTransaction { consumeCommandId(id) } }
        if (!fresh) return CommandResult(false, "이미 처리한 commandId")
        val s = snapshot ?: return CommandResult(false, "전체 동기화 기능 없음")
        return try { s(); CommandResult(true, "장부 전체를 드라이브에 올림") } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { CommandResult(false, "전체 동기화 시작 실패: ${e.message}") }
    }

    private suspend fun dispatch(cmd: RemoteCommand, remote: Boolean): CommandResult = when (cmd.type) {
        RemoteCommand.SEND_NOW, RemoteCommand.DRAIN_NOW -> {
            val expect = cmd.expectShas.filter { ReceiverCore.validSha(it) }
            if (cmd.type == RemoteCommand.SEND_NOW && expect.isNotEmpty()) {
                // 이번 배치 sha 가 모두 받기 장부에 오르거나 24시간이 지날 때까지 강제 수신 유지
                ledger.putString(DriveReceiver.KEY_EXPECT, expect.joinToString(","))
                ledger.putLong(DriveReceiver.KEY_EXPECT_UNTIL, clock.nowMs() + DriveReceiver.EXPECT_MS)
            } else {
                ledger.putLong(DriveReceiver.KEY_FORCE, 1)
            }
            wake()
            CommandResult(true, "받기 시작")
        }
        RemoteCommand.RESEND_VANISHED -> {
            val sha = cmd.sha
            val e = if (sha != null) ledger.get(sha) else null
            if (e == null || e.stateEnum != RecvState.VANISHED_UNKNOWN) CommandResult(false, "대상 아님")
            else {
                ledger.transition(e.sha, RecvState.RESEND_REQUESTED)
                wake()
                CommandResult(true, "다시 받기 허용")
            }
        }
        RemoteCommand.SET_CONFIG -> {
            val c = cmd.config
            if (c == null) CommandResult(false, "설정 값 없음") else { configStore.set(c); CommandResult(true, "설정 변경됨") }
        }
        RemoteCommand.CLEANUP_OPENED ->
            // 픽셀 화면 전용이라 원격으로는 받지 않는다.
            if (remote) CommandResult(false, "원격 불가") else { confirmer.recordButton(); CommandResult(true, "기록됨") }
        RemoteCommand.CONFIRM_VANISHED -> {
            val sha = cmd.sha
            if (sha == null) CommandResult(false, "sha 없음")
            else if (confirmer.userConfirmTransition(sha)) CommandResult(true, "포토 확인됨으로 확정") else CommandResult(false, "대상 아님")
        }
        RemoteCommand.CONFIRM_ALL_VANISHED -> {
            // 단건 확정과 같은 전이(userConfirmTransition)를 원인 불명 항목마다 적용. 드라이브 사본 정리는 handle() 이 커밋 뒤에 한다.
            val targets = ledger.all().filter { it.stateEnum == RecvState.VANISHED_UNKNOWN }.map { it.sha }
            val done = targets.filter { confirmer.userConfirmTransition(it) }
            if (done.isEmpty()) CommandResult(false, "대상 없음") else CommandResult(true, "${done.size}개를 포토 확인됨으로 확정", done)
        }
        else -> CommandResult(false, "알 수 없는 명령")
    }

    /**
     * "픽셀에서 지우기"(되돌릴 수 없는 파일 삭제라 DB 트랜잭션 안에서 하지 않는다):
     * (a) 한 트랜잭션: commandId 소비 + 대상(PUBLISHED·자기가 지운 적 없음·경로 있음)을 DELETING 으로 표시하고 그 시점의 드라이브 사본 ID 를 기록 -> 커밋
     * (b) 트랜잭션 밖: [MediaSink.deleteOwn] (격리 -> 해시 확인 -> 삭제)
     * (c) 항목마다 결과 확정: 지움 -> USER_DELETED, 못 지움 -> PUBLISHED 로 되돌림.
     * 중간에 앱이 죽으면 [recoverDeleting] 이 DELETING 항목을 이어서 처리한다.
     */
    private suspend fun handleDeleteReceived(cmd: RemoteCommand): CommandResult {
        val id = cmd.id
        if (id.isNullOrBlank()) return CommandResult(false, "commandId 필요")
        val s = sink ?: return CommandResult(false, "삭제 기능 없음")
        val list = cmd.shas.distinct()
        if (list.isEmpty()) return CommandResult(false, "sha 없음")
        if (list.size > RemoteCommand.MAX_SHAS) return CommandResult(false, "한 번에 ${RemoteCommand.MAX_SHAS}개까지")
        val marked = try {
            idMutex.withLock {
                ledger.inTransaction {
                    if (!consumeCommandId(id)) throw Rollback(CommandResult(false, "이미 처리한 commandId"))
                    val m = ArrayList<String>()
                    for (sha in list) {
                        if (!ReceiverCore.validSha(sha)) continue
                        val e = ledger.get(sha) ?: continue
                        if (e.stateEnum != RecvState.PUBLISHED || e.ownDeleted || e.path == null) continue
                        ledger.putString(DEL_COPIES + sha, ledger.copies(sha).joinToString(",") { it.driveFileId })
                        ledger.transition(sha, RecvState.DELETING)
                        m += sha
                    }
                    if (m.isEmpty()) throw Rollback(CommandResult(false, "대상 없음"))
                    m
                }
            }
        } catch (rb: Rollback) { return rb.result }
        val done = ArrayList<String>()
        for (sha in marked) if (finishDelete(s, sha, recovery = false)) done += sha
        for (sha in done) runCatching { confirmer.cleanAfterConfirm(sha) }   // 기록해 둔 사본만 정리
        runCatching { snapshot?.invoke() }
        return if (done.isEmpty()) CommandResult(false, "지우지 못함") else CommandResult(true, "${done.size}개를 픽셀에서 지움", done)
    }

    /** DELETING 항목 하나를 끝낸다. 지웠으면 true. recovery 면 원본·격리 파일이 모두 없을 때도 지운 것으로 확정한다. */
    private suspend fun finishDelete(s: MediaSink, sha: String, recovery: Boolean): Boolean {
        val e = ledger.get(sha) ?: return false
        if (e.stateEnum != RecvState.DELETING) return false
        val path = e.path
        val out = if (path == null) DeleteOutcome.REFUSED else s.deleteOwn(path, sha, e.mediaId)
        if (out == DeleteOutcome.PENDING) return false   // 격리 파일을 못 되돌림: DELETING 으로 남겨 recoverDeleting 이 이어받게 한다
        val deleted = out == DeleteOutcome.DELETED || (out == DeleteOutcome.GONE && recovery)
        ledger.transition(sha, if (deleted) RecvState.USER_DELETED else RecvState.PUBLISHED)
        return deleted
    }

    /** 앱 시작 때: 삭제 진행 중으로 남은 항목을 이어서 처리한다(파일이 남았으면 지우고, 없으면 확정). */
    suspend fun recoverDeleting() {
        val s = sink ?: return
        val done = ArrayList<String>()
        for (e in ledger.all()) if (e.stateEnum == RecvState.DELETING) {
            if (runCatching { finishDelete(s, e.sha, recovery = true) }.getOrDefault(false)) done += e.sha
        }
        for (sha in done) runCatching { confirmer.cleanAfterConfirm(sha) }
        if (done.isNotEmpty()) runCatching { snapshot?.invoke() }
    }

    /** 최근 명령 결과(최대 20개)를 장부 옆에 쌓아 status.json 으로 내보낸다. */
    suspend fun recordResult(cmd: RemoteCommand, r: CommandResult) {
        val old = ledger.getString("cmdResults")?.let { runCatching { JSONArray(it) }.getOrNull() } ?: JSONArray()
        val list = ArrayList<JSONObject>()
        for (i in 0 until old.length()) list += old.getJSONObject(i)
        list += JSONObject().put("id", cmd.id ?: "").put("type", cmd.type).put("ok", r.ok).put("msg", r.message).put("at", clock.nowMs())
        val trimmed = list.takeLast(20)
        ledger.putString("cmdResults", JSONArray(trimmed).toString())
    }

    suspend fun results(): JSONArray = ledger.getString("cmdResults")?.let { runCatching { JSONArray(it) }.getOrNull() } ?: JSONArray()
}
