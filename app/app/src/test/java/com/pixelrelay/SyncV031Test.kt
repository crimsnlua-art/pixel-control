package com.pixelrelay

import com.pixelrelay.core.CmdResultInfo
import com.pixelrelay.core.ConfirmAllText
import com.pixelrelay.core.LedgerSnapshot
import com.pixelrelay.core.PixelStatus
import com.pixelrelay.core.LedgerItem
import com.pixelrelay.core.AutoCleanPolicy
import com.pixelrelay.core.GB
import com.pixelrelay.core.Hashing
import com.pixelrelay.core.SnapItem
import com.pixelrelay.core.RecvState
import com.pixelrelay.core.ReceiverConfig
import com.pixelrelay.core.RemoteCommand
import com.pixelrelay.core.SendState
import com.pixelrelay.core.SenderHomeInput
import com.pixelrelay.core.SenderHomeStatus
import com.pixelrelay.core.SenderStatusKind
import com.pixelrelay.core.StageCounts
import com.pixelrelay.core.StatusCounts
import com.pixelrelay.core.db.RecvChange
import com.pixelrelay.core.db.SendEntry
import com.pixelrelay.receiver.CommandHandler
import com.pixelrelay.receiver.LedgerSnapshotWriter
import com.pixelrelay.receiver.ReceiverConfigStore
import com.pixelrelay.sender.ConfirmAllTracker
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 0.3.1: 드라이브 경유 전체 동기화 · 모두 확정 결과 · 홈 진행 표시. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncV031Test {
    private val dbs = ArrayList<com.pixelrelay.core.db.AppDb>()
    @After fun tearDown() { dbs.forEach { runCatching { it.close() } } }
    private fun env() = SendEnv(TestDb.memory().also { dbs += it })

    private fun statusDoc(recv: RecvEnv, seq: Long, changes: List<RecvChange>, results: List<CmdResultInfo> = emptyList()): String {
        val st = PixelStatus(1L, 80, false, 30.0, StatusCounts(0, 0, 0, 0), 0, ReceiverConfig(), emptyList(), seq, "t", recv.clock.nowMs())
        return st.toJson()
            .put("changes", JSONArray().also { a -> changes.forEach { a.put(JSONObject().put("sha", it.sha).put("state", it.state).put("at", it.at).put("seq", it.seq)) } })
            .put("commandResults", JSONArray().also { a -> results.forEach { a.put(it.toJson()) } })
            .toString()
    }

    /** 보내는 폰에 파일 3개를 올리고 픽셀이 받은 뒤, 픽셀 변화 기록을 600개 더 쌓는다(최근 500건 창을 넘김). */
    private suspend fun setup(e: SendEnv, recv: RecvEnv): List<String> {
        val bs = (1..3).map { randomBytes(500, 300L + it) }
        bs.forEachIndexed { i, b -> e.source.add("q$i.jpg", b) }
        e.registerNow()
        val shas = bs.mapIndexed { i, b -> recv.receiveWhole(b, "q$i.jpg") }
        recv.ledger.transition(shas[0], RecvState.PHOTOS_CONFIRMED)
        recv.ledger.transition(shas[1], RecvState.VANISHED_UNKNOWN)
        repeat(600) { recv.db.recv().insertChange(RecvChange(sha = shas[2], state = "PUBLISHED", at = 1)) }
        return shas
    }

    private suspend fun recent(recv: RecvEnv, n: Int): List<RecvChange> {
        val max = recv.ledger.maxSeq()
        return recv.ledger.changesSince(max - n, n)
    }

    @Test
    fun `최근 500건을 넘는 빈틈도 스냅숏으로 복구되고 needsFull 이 꺼진다`() = runBlocking {
        val recv = RecvEnv()
        try {
            val e = env()
            val shas = setup(e, recv)
            val max = recv.ledger.maxSeq()
            assertTrue(max > 500)
            e.drive.statusJson = statusDoc(recv, max, recent(recv, 500))
            LedgerSnapshotWriter(recv.ledger, e.drive, recv.clock).publish()

            e.engine.syncDriveStatusIfDue(force = true, lanOk = false)
            assertEquals(SendState.PHOTOS_CONFIRMED, e.ledger.get(shas[0])!!.stateEnum)
            assertEquals(SendState.VANISHED_UNKNOWN, e.ledger.get(shas[1])!!.stateEnum)
            assertEquals(max, e.sync.lastSeq())
            assertFalse(e.sync.needsFull())
        } finally { recv.close() }
    }

    @Test
    fun `스냅숏 없이 빈틈이면 needsFull 이 켜지고 전체 동기화 요청을 30분에 한 번만 보낸다`() = runBlocking {
        val recv = RecvEnv()
        try {
            val e = env()
            setup(e, recv)
            val max = recv.ledger.maxSeq()
            e.drive.statusJson = statusDoc(recv, max, recent(recv, 500))
            e.engine.syncDriveStatusIfDue(force = true)
            assertTrue(e.sync.needsFull())
            assertEquals(1, e.drive.createdCommands.count { it.contains(RemoteCommand.SYNC_LEDGER) })
            e.clock.advanceMin(10)
            e.engine.syncDriveStatusIfDue(force = true)
            assertEquals(1, e.drive.createdCommands.count { it.contains(RemoteCommand.SYNC_LEDGER) })
            e.clock.advanceMin(31)
            e.engine.syncDriveStatusIfDue(force = true)
            assertEquals(2, e.drive.createdCommands.count { it.contains(RemoteCommand.SYNC_LEDGER) })
        } finally { recv.close() }
    }

    @Test
    fun `오래된 스냅숏은 needsFull 을 끄지 않고 사용자 다시 보내기 요청을 되돌리지 않는다`() = runBlocking {
        val recv = RecvEnv()
        try {
            val e = env()
            val shas = setup(e, recv)
            val old = LedgerSnapshot(4, recv.clock.nowMs(), listOf(SnapItem(shas[0], "PHOTOS_CONFIRMED", 3), SnapItem(shas[1], "VANISHED_UNKNOWN", 4)))
            e.drive.ledgerJson = old.toJson().toString()
            val max = recv.ledger.maxSeq()
            e.drive.statusJson = statusDoc(recv, max, recent(recv, 500))
            e.ledger.tryTransition(shas[1], SendState.VANISHED_UNKNOWN)
            e.ledger.requestResend(shas[1])
            e.engine.syncDriveStatusIfDue(force = true)
            assertTrue(e.sync.needsFull())
            assertTrue(e.sync.lastSeq() < max)
            assertEquals(SendState.RESEND_PENDING, e.ledger.get(shas[1])!!.stateEnum)
        } finally { recv.close() }
    }

    @Test
    fun `대상 없음 결과를 받으면 전체 동기화 요청을 바로 보내고 결과를 기억한다`() = runBlocking {
        val recv = RecvEnv()
        try {
            val e = env()
            val tr = ConfirmAllTracker(e.meta, e.clock)
            tr.started("cid-1")
            assertTrue(tr.pending())
            e.drive.statusJson = statusDoc(recv, 0, emptyList(), listOf(CmdResultInfo("cid-1", RemoteCommand.CONFIRM_ALL_VANISHED, false, "대상 없음", 5)))
            e.engine.syncDriveStatusIfDue(force = true)
            val s = tr.state()
            assertTrue(s.hasResult); assertFalse(s.ok); assertEquals("대상 없음", s.msg)
            assertEquals(1, e.drive.createdCommands.count { it.contains(RemoteCommand.SYNC_LEDGER) })
            e.engine.syncDriveStatusIfDue(force = true)
            assertEquals(1, e.drive.createdCommands.count { it.contains(RemoteCommand.SYNC_LEDGER) })
        } finally { recv.close() }
    }

    @Test
    fun `픽셀은 전체 동기화 요청과 모두 확정 처리 직후 스냅숏을 올린다`() = runBlocking {
        val env = RecvEnv()
        try {
            var n = 0
            val h = CommandHandler(env.ledger, ReceiverConfigStore(env.meta), env.confirmer, env.clock, snapshot = { n++ })
            assertTrue(h.handle(RemoteCommand(RemoteCommand.SYNC_LEDGER, id = "s1"), remote = true).ok)
            assertEquals(1, n)
            val r = h.handle(RemoteCommand(RemoteCommand.CONFIRM_ALL_VANISHED, id = "c1"), remote = true)
            assertFalse(r.ok); assertEquals("대상 없음", r.message)
            assertEquals(2, n)
            val bare = CommandHandler(env.ledger, ReceiverConfigStore(env.meta), env.confirmer, env.clock)
            assertFalse(bare.handle(RemoteCommand(RemoteCommand.SYNC_LEDGER, id = "s2"), remote = true).ok)
            val sha = env.receiveWhole(randomBytes(300, 9), "z.jpg")
            LedgerSnapshotWriter(env.ledger, env.drive, env.clock).publish()
            val snap = LedgerSnapshot.fromJson(JSONObject(env.drive.ledgerJson!!))
            assertEquals(env.ledger.maxSeq(), snap.maxSeq)
            assertEquals(listOf(SnapItem(sha, "PUBLISHED", env.ledger.get(sha)!!.seq)), snap.items)
        } finally { env.close() }
    }

    // ---------- 교차검증 지적 반영 ----------

    /** 보내는 폰에 파일 1개를 등록하고 장부 항목 sha 를 돌려준다. */
    private suspend fun one(e: SendEnv, seed: Long): String {
        val b = randomBytes(400, seed)
        e.source.add("o$seed.jpg", b)
        e.registerNow()
        return Hashing.sha256Hex(b)
    }

    @Test
    fun `지적1 오래된 스냅숏이 재전송으로 새로 도착한 항목을 원인 불명으로 되돌리지 못한다`() = runBlocking {
        val e = env()
        val sha = one(e, 1)
        e.ledger.transition(sha, SendState.RECEIVED)
        e.sync.applyChanges(listOf(LedgerItem(sha, "VANISHED_UNKNOWN", 1, 5)))     // 원격 seq 5 에서 원인 불명을 알게 됨
        assertEquals(SendState.VANISHED_UNKNOWN, e.ledger.get(sha)!!.stateEnum)
        e.ledger.requestResend(sha)
        assertTrue(e.ledger.resendConfirmed(sha))
        e.ledger.transition(sha, SendState.RECEIVED)                                 // 다시 보내서 도착
        val stale = LedgerSnapshot(5, 1, listOf(SnapItem(sha, "VANISHED_UNKNOWN", 5)))
        assertTrue(e.sync.applyDriveDoc(stale, emptyList(), 5, 1))
        assertEquals(SendState.RECEIVED, e.ledger.get(sha)!!.stateEnum)
        // 재전송 진행 중(WAITING)이어도 같다
        val sha2 = one(e, 2)
        e.ledger.transition(sha2, SendState.RECEIVED)
        e.sync.applyChanges(listOf(LedgerItem(sha2, "VANISHED_UNKNOWN", 1, 6)))
        e.ledger.requestResend(sha2); e.ledger.resendConfirmed(sha2)
        assertEquals(SendState.WAITING, e.ledger.get(sha2)!!.stateEnum)
        e.sync.applyDriveDoc(LedgerSnapshot(6, 2, listOf(SnapItem(sha2, "VANISHED_UNKNOWN", 6))), emptyList(), 6, 1)
        assertEquals(SendState.WAITING, e.ledger.get(sha2)!!.stateEnum)
    }

    @Test
    fun `지적2 다시 보내기 중 더 새로운 도착·확정 스냅숏은 반영하고, 반영 못 하면 체크포인트를 완료로 보지 않는다`() = runBlocking {
        val e = env()
        val a = one(e, 11); val b = one(e, 12); val c = one(e, 13)
        for (x in listOf(a, b, c)) { e.ledger.transition(x, SendState.RECEIVED) }
        e.sync.applyChanges(listOf(LedgerItem(a, "VANISHED_UNKNOWN", 1, 1), LedgerItem(b, "VANISHED_UNKNOWN", 1, 2), LedgerItem(c, "VANISHED_UNKNOWN", 1, 3)))
        for (x in listOf(a, b, c)) e.ledger.requestResend(x)
        // a: 픽셀이 다시 받아 PUBLISHED, b: 이미 포토 확인됨(CLEANED), c: 아직 원인 불명(픽셀이 요청을 못 봄 -> 반영할 새 정보 없음)
        val snap = LedgerSnapshot(9, 10, listOf(SnapItem(a, "PUBLISHED", 7), SnapItem(b, "CLEANED", 8), SnapItem(c, "VANISHED_UNKNOWN", 9)))
        assertFalse(e.sync.applyDriveDoc(snap, emptyList(), 9, 77))
        assertEquals(SendState.RECEIVED, e.ledger.get(a)!!.stateEnum)
        assertEquals(SendState.PHOTOS_CONFIRMED, e.ledger.get(b)!!.stateEnum)
        assertEquals(SendState.RESEND_PENDING, e.ledger.get(c)!!.stateEnum)
        // c 를 못 맞췄으므로 완료 아님: lastSeq 안 올라가고 needsFull 유지, 스냅숏 마커 없음
        assertTrue(e.sync.needsFull())
        assertTrue(e.sync.lastSeq() < 9)
        assertEquals(null, e.meta.getLong(com.pixelrelay.sender.LedgerSync.KEY_SNAP_SEEN))
        // 픽셀이 요청을 받아 c 를 PUBLISHED 로 올린 새 스냅숏 -> 완료, 마커 저장
        val snap2 = LedgerSnapshot(12, 20, listOf(SnapItem(a, "PUBLISHED", 7), SnapItem(b, "CLEANED", 8), SnapItem(c, "PUBLISHED", 12)))
        assertTrue(e.sync.applyDriveDoc(snap2, emptyList(), 12, 88))
        assertEquals(SendState.RECEIVED, e.ledger.get(c)!!.stateEnum)
        assertEquals(12L, e.sync.lastSeq())
        assertFalse(e.sync.needsFull())
        assertEquals(20L, e.meta.getLong(com.pixelrelay.sender.LedgerSync.KEY_SNAP_SEEN))
        assertEquals(88L, e.meta.getLong(com.pixelrelay.sender.LedgerSync.KEY_SNAP_APPLIED_AT))
    }

    @Test
    fun `지적3 전체 동기화 요청은 commandId 필수이고 한 번만 처리하며 스냅숏 올리기는 합쳐진다`() = runBlocking {
        val env = RecvEnv()
        try {
            var n = 0
            val h = CommandHandler(env.ledger, ReceiverConfigStore(env.meta), env.confirmer, env.clock, snapshot = { n++ })
            val noId = h.handle(RemoteCommand(RemoteCommand.SYNC_LEDGER), remote = true)
            assertFalse(noId.ok); assertEquals("commandId 필요", noId.message); assertEquals(0, n)
            assertTrue(h.handle(RemoteCommand(RemoteCommand.SYNC_LEDGER, id = "dup"), remote = true).ok)
            val again = h.handle(RemoteCommand(RemoteCommand.SYNC_LEDGER, id = "dup"), remote = true)
            assertFalse(again.ok); assertEquals("이미 처리한 commandId", again.message)
            assertEquals(1, n)
            // 동시에 여러 번 요청해도 한 번에 하나만 올리고, 진행 중 요청은 합쳐 한 번만 더 올린다
            env.drive.ledgerPutHook = { kotlinx.coroutines.yield(); kotlinx.coroutines.yield() }
            val w = LedgerSnapshotWriter(env.ledger, env.drive, env.clock)
            List(5) { async { w.publishCoalesced() } }.awaitAll()
            assertEquals(2, env.drive.ledgerPuts)
            w.publishCoalesced()
            assertEquals(3, env.drive.ledgerPuts)
        } finally { env.close() }
    }

    @Test
    fun `지적4 결과나 스냅숏을 기다리는 동안만 후속 실행을 예약하고 완료·만료에서 멈춘다`() = runBlocking {
        val recv = RecvEnv()
        try {
            val e = env()
            val tr = ConfirmAllTracker(e.meta, e.clock)
            assertFalse(e.engine.runOnce().followUpSoon)
            tr.started("w1")
            assertTrue(e.engine.runOnce().followUpSoon)
            // 결과가 오면 멈춘다
            e.drive.statusJson = statusDoc(recv, 0, emptyList(), listOf(CmdResultInfo("w1", RemoteCommand.CONFIRM_ALL_VANISHED, true, "3개를 포토 확인됨으로 확정", 5)))
            e.engine.syncDriveStatusIfDue(force = true)
            assertFalse(e.engine.runOnce().followUpSoon)
            // 새 명령을 보내고 결과가 안 와도 1시간이 지나면 멈춘다
            tr.started("w2")
            assertTrue(e.engine.runOnce().followUpSoon)
            e.clock.advanceMin(61)
            assertFalse(e.engine.runOnce().followUpSoon)
        } finally { recv.close() }
    }

    @Test
    fun `지적5 스냅숏 반영 마커는 반영이 끝난 뒤에만 남는다`() = runBlocking {
        val recv = RecvEnv()
        try {
            val e = env()
            val shas = setup(e, recv)
            e.drive.statusJson = statusDoc(recv, recv.ledger.maxSeq(), recent(recv, 500))
            LedgerSnapshotWriter(recv.ledger, e.drive, recv.clock).publish()
            assertEquals(null, e.meta.getLong(com.pixelrelay.sender.LedgerSync.KEY_SNAP_SEEN))
            e.engine.syncDriveStatusIfDue(force = true)
            val at = LedgerSnapshot.fromJson(JSONObject(e.drive.ledgerJson!!)).at
            assertEquals(at, e.meta.getLong(com.pixelrelay.sender.LedgerSync.KEY_SNAP_SEEN))
            assertEquals(e.clock.nowMs(), e.meta.getLong(com.pixelrelay.sender.LedgerSync.KEY_SNAP_APPLIED_AT))
            assertEquals(SendState.PHOTOS_CONFIRMED, e.ledger.get(shas[0])!!.stateEnum)
        } finally { recv.close() }
    }

    @Test
    fun `자동 공간 확보 - 공간이 넉넉해도 도착 1시간 넘은 항목이 있으면 2시간마다 실행`() {
        val now = 100_000_000L
        val h = 3_600_000L
        val free = 13 * GB
        assertTrue(AutoCleanPolicy.shouldRun(free, 166, 0, now, oldestPublishedAt = now - h))              // 처음 + 정확히 1시간
        assertFalse(AutoCleanPolicy.shouldRun(free, 166, 0, now, oldestPublishedAt = now - h + 1))         // 1시간 안 된 항목만
        assertFalse(AutoCleanPolicy.shouldRun(free, 166, 0, now, oldestPublishedAt = 0))                   // 시각 모름
        assertFalse(AutoCleanPolicy.shouldRun(free, 0, 0, now, oldestPublishedAt = now - 5 * h))          // 대기 없음
        assertFalse(AutoCleanPolicy.shouldRun(free, 166, now - 2 * h + 1, now, oldestPublishedAt = now - 5 * h)) // 2시간 간격
        assertTrue(AutoCleanPolicy.shouldRun(free, 166, now - 2 * h, now, oldestPublishedAt = now - 5 * h))
        // 공간 부족이면 예전처럼 30분 간격(도착 시각과 무관)
        assertTrue(AutoCleanPolicy.shouldRun(5 * GB, 3, now - 30 * 60_000L, now, oldestPublishedAt = now - 60_000))
        assertFalse(AutoCleanPolicy.shouldRun(5 * GB, 3, now - 30 * 60_000L + 1, now, oldestPublishedAt = now - 60_000))
    }

    // ---------- 재검토 지적 반영 ----------

    @Test
    fun `재검토1 허용되지 않는 전이 항목이 섞여도 정상 항목은 반영되고 체크포인트가 저장된다`() = runBlocking {
        val e = env()
        val bad = one(e, 21); val good = one(e, 22)
        e.ledger.transition(bad, SendState.FAILED, "x")
        val snap = LedgerSnapshot(7, 5, listOf(SnapItem(bad, "PUBLISHED", 6), SnapItem(good, "PHOTOS_CONFIRMED", 7)))
        assertTrue(e.sync.applyDriveDoc(snap, emptyList(), 7, 9))
        assertEquals(SendState.FAILED, e.ledger.get(bad)!!.stateEnum)               // 허용 안 된 전이는 건드리지 않는다
        assertEquals(SendState.PHOTOS_CONFIRMED, e.ledger.get(good)!!.stateEnum)    // 같은 트랜잭션의 정상 항목은 롤백되지 않는다
        assertEquals(7L, e.sync.lastSeq())
        assertFalse(e.sync.needsFull())
        assertEquals(5L, e.meta.getLong(com.pixelrelay.sender.LedgerSync.KEY_SNAP_SEEN))
    }

    @Test
    fun `재검토2 0_3_0 에서 넘어온 장부는 업데이트 전 체크포인트 이하의 오래된 스냅숏 항목을 적용하지 않는다`() = runBlocking {
        val e = env()
        val w = one(e, 31); val r = one(e, 32); val p = one(e, 33); val fresh = one(e, 34)
        e.ledger.transition(r, SendState.RECEIVED)
        e.ledger.transition(p, SendState.RECEIVED)
        e.ledger.transition(p, SendState.VANISHED_UNKNOWN)
        e.ledger.requestResend(p)
        e.ledger.transition(w, SendState.RECEIVED); e.ledger.transition(w, SendState.VANISHED_UNKNOWN)
        e.ledger.requestResend(w); e.ledger.resendConfirmed(w)                         // w = WAITING(재전송 진행)
        e.meta.putLong(com.pixelrelay.sender.LedgerSync.KEY_LAST, 10)                  // 0.3.0 체크포인트, rseq 키는 없음
        val stale = LedgerSnapshot(12, 5, listOf(
            SnapItem(w, "VANISHED_UNKNOWN", 8), SnapItem(r, "VANISHED_UNKNOWN", 9), SnapItem(p, "PUBLISHED", 7), SnapItem(fresh, "PUBLISHED", 12),
        ))
        e.sync.applyDriveDoc(stale, emptyList(), 12, 1)
        assertEquals(SendState.WAITING, e.ledger.get(w)!!.stateEnum)
        assertEquals(SendState.RECEIVED, e.ledger.get(r)!!.stateEnum)
        assertEquals(SendState.RESEND_PENDING, e.ledger.get(p)!!.stateEnum)
        assertEquals(SendState.RECEIVED, e.ledger.get(fresh)!!.stateEnum)              // 체크포인트보다 새로운 것은 반영
        assertEquals(12L, e.sync.lastSeq())
        // 하한은 처음 값(10)으로 고정: lastSeq 가 올라가도 바뀌지 않는다
        assertEquals(10L, e.meta.getLong("syncUpgradeFloor"))
    }

    @Test
    fun `재검토3 재요청이 후속 작업 만료를 늘리지 않고 반영 성공하면 대기 표시가 정리된다`() = runBlocking {
        val recv = RecvEnv()
        try {
            val e = env()
            val shas = setup(e, recv)
            val max = recv.ledger.maxSeq()
            e.drive.statusJson = statusDoc(recv, max, recent(recv, 500))
            e.engine.syncDriveStatusIfDue(force = true)                                // t0: 첫 요청
            assertTrue(e.engine.waitingForPixelReply(e.clock.nowMs()))
            e.clock.advanceMin(31)
            e.engine.syncDriveStatusIfDue(force = true)                                // t0+31분: 재요청(최소 간격 지남)
            assertEquals(2, e.drive.createdCommands.count { it.contains(RemoteCommand.SYNC_LEDGER) })
            assertTrue(e.engine.waitingForPixelReply(e.clock.nowMs()))
            e.clock.advanceMin(30)                                                     // t0+61분: 최초 시작 기준 1시간 지남
            assertFalse(e.engine.waitingForPixelReply(e.clock.nowMs()))
            // 스냅숏이 와서 반영되면 둘 다 정리
            LedgerSnapshotWriter(recv.ledger, e.drive, recv.clock).publish()
            e.engine.syncDriveStatusIfDue(force = true)
            assertFalse(e.sync.needsFull())
            assertEquals(0L, e.meta.getLong("syncWaitSince") ?: 0L)
            assertEquals(0L, e.meta.getLong(com.pixelrelay.sender.SenderEngine.KEY_SYNC_REQ_AT) ?: 0L)
            assertEquals(SendState.PHOTOS_CONFIRMED, e.ledger.get(shas[0])!!.stateEnum)
        } finally { recv.close() }
    }

    // ---------- 홈 ----------

    private fun ent(sha: String, st: SendState) = SendEntry(
        sha = sha, mediaId = 1, uri = "u", name = "$sha.jpg", size = 10, takenAt = 0, mime = "image/jpeg",
        relPath = "DCIM/", isVideo = false, state = st.name, createdAt = 100, stateAt = 100,
    )

    @Test
    fun `드라이브에 올림은 보낼 차례와 따로 세고 보낼 차례 바로 아래 카드로 보인다`() {
        val l = listOf(ent("a", SendState.IN_DRIVE), ent("b", SendState.IN_DRIVE), ent("c", SendState.WAITING))
        val i = SenderHomeInput.from(l, true, true, 0)
        assertEquals(1, i.waiting); assertEquals(2, i.inDrive)
        assertEquals(SenderStatusKind.QUEUED, SenderHomeStatus.decide(i).first)
        val j = SenderHomeInput.from(l.take(2), true, true, 0)
        assertEquals(0, j.waiting)
        val (k, card) = SenderHomeStatus.decide(j)
        assertEquals(SenderStatusKind.IN_DRIVE_WAIT, k)
        assertTrue(card.detail.startsWith("2장"))
        val m = l.take(2) + ent("p", SendState.RESEND_PENDING) + ent("f", SendState.FAILED)
        assertEquals(SenderStatusKind.IN_DRIVE_WAIT, SenderHomeStatus.decide(SenderHomeInput.from(m, true, true, 0)).first)
    }

    @Test
    fun `단계 숫자 줄과 전체 진행 막대는 건너뜀과 시험 파일을 뺀다`() {
        val l = listOf(
            ent("a", SendState.WAITING), ent("b", SendState.RESEND_PENDING), ent("c", SendState.SENDING_LAN), ent("d", SendState.IN_DRIVE),
            ent("e", SendState.RECEIVED), ent("f", SendState.PHOTOS_CONFIRMED), ent("g", SendState.PHOTOS_CONFIRMED),
            ent("h", SendState.FAILED), ent("i", SendState.VANISHED_UNKNOWN), ent("j", SendState.SKIPPED), ent("mtrial", SendState.PHOTOS_CONFIRMED),
        )
        val s = SenderHomeInput.from(l, true, true, 0).stages
        assertEquals(StageCounts(waiting = 2, toPixel = 2, atPixel = 1, uploaded = 2, problems = 2), s)
        assertEquals(9, s.total)
        assertEquals("이 폰 대기 2 · 픽셀로 가는 중 2 · 픽셀 도착 1 · 포토 올라감 2 · 문제 2", s.line())
        assertEquals(2f / 9, s.progress!!, 0.0001f)
        assertEquals("전체 2 / 9 올라감 (22%)", s.progressText())
        assertEquals("", StageCounts().line())
        assertNull(StageCounts().progress)
        assertEquals("포토 올라감 3", StageCounts(uploaded = 3).line())
    }

    @Test
    fun `모두 확정 결과 문구`() {
        val now = 10_000_000_000L
        fun t(id: String?, has: Boolean, ok: Boolean, msg: String, left: Int, sent: Long = now) = ConfirmAllText.line(id, sent, has, ok, msg, left, now)
        assertNull(t(null, false, false, "", 0))
        assertEquals("픽셀 처리 기다리는 중(드라이브 경유는 몇 분 걸림)", t("x", false, false, "", 0))
        assertEquals("픽셀이 12개 확정 · 반영 중", t("x", true, true, "12개를 포토 확인됨으로 확정", 5))
        assertEquals("픽셀이 12개 확정 · 반영됨", t("x", true, true, "12개를 포토 확인됨으로 확정", 0))
        assertEquals("픽셀에 원인 불명 항목 없음 — 장부를 다시 맞추는 중", t("x", true, false, "대상 없음", 3))
        assertEquals("픽셀이 처리하지 못했습니다: commandId 필요", t("x", true, false, "commandId 필요", 3))
        assertNull(t("x", true, true, "1개", 0, sent = now - ConfirmAllText.DAY_MS - 1))
    }

    @Test
    fun `도착 카드 문구와 마지막 시각 줄`() {
        val c = SenderHomeStatus.decide(SenderHomeInput(true, true, 0, false, 0, 0, 0, 0, 0, 0, atPixel = 4)).second
        assertEquals("픽셀에 도착 4장 · 포토 확인 전", c.title)
        assertEquals("업로드 여부는 픽셀 공간 확보 때 확인됩니다.", c.detail)
        assertEquals("마지막 보냄 3분 전 · 픽셀 소식 없음",
            com.pixelrelay.core.HomeAgo.line(1, 0, 2) { t, _ -> if (t <= 0) "없음" else "3분 전" })
    }
}
