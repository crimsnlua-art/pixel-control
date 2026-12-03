package com.pixelrelay

import com.pixelrelay.core.RecvState
import com.pixelrelay.core.RemoteCommand
import com.pixelrelay.core.SendState
import com.pixelrelay.core.SenderSettings
import com.pixelrelay.receiver.CommandHandler
import com.pixelrelay.receiver.MediaSink
import com.pixelrelay.receiver.ReceiverConfigStore
import com.pixelrelay.sender.DriveSender
import com.pixelrelay.sender.LanSender
import com.pixelrelay.sender.ManualSendSet
import com.pixelrelay.sender.PixelApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 0.3.2 교차검증 지적(must) 재현·수정 확인. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Round8Test {
    private val envs = ArrayList<RecvEnv>()
    private val dbs = ArrayList<com.pixelrelay.core.db.AppDb>()
    @After fun tearDown() { envs.forEach { runCatching { it.close() } }; dbs.forEach { runCatching { it.close() } } }
    private fun renv() = RecvEnv().also { envs += it }
    private fun senv() = SendEnv(TestDb.memory().also { dbs += it })
    private fun del(vararg shas: String, id: String = "d-1") = RemoteCommand(RemoteCommand.DELETE_RECEIVED, id = id, shas = shas.toList())

    // ---- must 2: 사용자 삭제의 드라이브 정리는 명령 시점에 기록된 사본만 ----
    @Test
    fun `지운 뒤 다른 폰이 올린 같은 sha 사본은 USER_DELETED 만으로 지우지 않는다`() = runBlocking {
        val e = renv()
        val b = randomBytes(900, 801)
        val sha = e.receiveWhole(b, "a.jpg")
        val a = e.drive.put(sha, "a.jpg", b); e.ledger.attachCopy(sha, a.id, 900)
        val h = CommandHandler(e.ledger, ReceiverConfigStore(e.meta), e.confirmer, e.clock, sink = e.sink)
        assertTrue(h.handle(del(sha), remote = true).ok)
        assertTrue(e.ledger.copies(sha).isEmpty())                                  // 명령 시점 사본은 정리됨
        val late = e.drive.put(sha, "a2.jpg", b); e.ledger.attachCopy(sha, late.id, 900)   // 나중에 다른 폰이 올림
        e.cleaner.clean(sha); e.cleaner.cleanAllConfirmed()
        assertEquals(listOf(late.id), e.ledger.copies(sha).map { it.driveFileId })   // 보존
    }

    // ---- must 3: 보내지 않기 경쟁 ----
    @Test
    fun `보내지 않기 뒤에 이미 집어 든 항목은 LAN 으로 보내지 않는다`() = runBlocking {
        val recv = renv()
        val e = senv()
        e.source.add("a.jpg", randomBytes(1000, 802), modifiedSec = 1000)
        e.settings = SenderSettings(roleSetAtSec = 0)
        e.scanner.scan()
        val stale = e.db.send().all().single()                       // 엔진이 목록을 집어 든 시점의 사본
        e.ledger.excludeWaiting(listOf(stale.sha))                   // 그 뒤 사용자가 보내지 않기
        val api = CoreBackedPixelApi(recv)
        LanSender(e.source, e.ledger, e.clock, 4096).send(stale, api, e.clock.nowMs() + 60_000)
        assertEquals(0, api.beginCalls)
        assertEquals(SendState.SKIPPED, e.ledger.get(stale.sha)!!.stateEnum)
    }

    @Test
    fun `보내지 않기 뒤에 이미 집어 든 항목은 드라이브로도 올리지 않는다`() = runBlocking {
        val e = senv()
        e.source.add("a.jpg", randomBytes(1000, 803), modifiedSec = 1000)
        e.settings = SenderSettings(roleSetAtSec = 0)
        e.scanner.scan()
        val stale = e.db.send().all().single()
        e.ledger.excludeWaiting(listOf(stale.sha))
        DriveSender(e.source, e.ledger, e.drive, e.clock, 4096).send(stale, e.clock.nowMs() + 60_000)
        assertTrue(e.drive.listQueue().isEmpty())
        assertEquals(SendState.SKIPPED, e.ledger.get(stale.sha)!!.stateEnum)
    }

    // ---- must 4: 실행 중 자동 보내기를 끄면 다음 파일부터 멈춘다 ----
    @Test
    fun `실행 중에 자동 보내기를 끄면 아직 시작 안 한 파일은 보내지 않는다`() = runBlocking {
        val recv = renv()
        val e = senv()
        e.source.add("a.jpg", randomBytes(1000, 804), modifiedSec = 1000)
        e.source.add("b.jpg", randomBytes(1000, 805), modifiedSec = 1000)
        e.settings = SenderSettings(roleSetAtSec = 0)
        val inner = CoreBackedPixelApi(recv)
        e.lanApi = object : PixelApi by inner {
            override suspend fun begin(sha: String, name: String, size: Long, takenAt: Long, mime: String) =
                inner.begin(sha, name, size, takenAt, mime).also { e.settings = e.settings.copy(autoSend = false) }   // 첫 파일 중 사용자가 끔
        }
        e.engine.runOnce()
        assertEquals(1, inner.beginCalls)
        assertEquals(1, e.db.send().all().count { it.stateEnum == SendState.WAITING })
    }

    // ---- must 5: ManualSendSet 직렬화 ----
    @Test
    fun `동시에 add 해도 하나도 잃지 않는다`() = runBlocking {
        val e = senv()
        val set = ManualSendSet(e.meta)
        val shas = (1..60).map { it.toString().padStart(64, '0') }
        shas.map { s -> async(Dispatchers.Default) { set.add(listOf(s)) } }.awaitAll()
        assertEquals(shas.toSet(), set.all())
    }

    // ---- must 6: 파일 삭제는 DB 트랜잭션 밖 + '삭제 진행 중' 표시가 먼저 커밋 ----
    private class SpySink(val d: MediaSink, val onDelete: () -> Unit) : MediaSink by d {
        override fun deleteOwn(path: String, sha: String, mediaId: Long?): com.pixelrelay.receiver.DeleteOutcome { onDelete(); return d.deleteOwn(path, sha, mediaId) }
    }

    @Test
    fun `파일 삭제는 트랜잭션 밖에서 하고 그 시점 장부는 삭제 진행 중이다`() = runBlocking {
        val e = renv()
        val sha = e.receiveWhole(randomBytes(900, 806), "a.jpg")
        var inTx = true
        var stateAtDelete: String? = null
        val spy = SpySink(e.sink) {
            inTx = e.db.inTransaction()
            e.db.openHelper.readableDatabase.query("SELECT state FROM recv_entry WHERE sha = ?", arrayOf<Any>(sha)).use { if (it.moveToFirst()) stateAtDelete = it.getString(0) }
        }
        val h = CommandHandler(e.ledger, ReceiverConfigStore(e.meta), e.confirmer, e.clock, sink = spy)
        assertTrue(h.handle(del(sha), remote = true).ok)
        assertFalse(inTx)
        assertEquals(RecvState.DELETING.name, stateAtDelete)
        assertEquals(RecvState.USER_DELETED, e.ledger.get(sha)!!.stateEnum)
    }

    // ---- must 1: 격리 후 검증 ----
    @Test
    fun `해시가 다르면 원래 이름으로 되돌리고 MediaStore 는 건드리지 않는다`() {
        val e = renv()
        val f = java.io.File(e.dir, "a.jpg").also { it.writeBytes(randomBytes(500, 810)) }
        val other = "e".repeat(64)
        assertEquals(com.pixelrelay.receiver.DeleteOutcome.REFUSED, e.sink.deleteOwn(f.absolutePath, other, 7L))
        assertTrue(f.exists()); assertEquals(500, f.length().toInt())
        assertTrue(e.index.rescanned.isEmpty())
        assertFalse(java.io.File(e.dir, ".trash/$other").exists())
    }

    @Test
    fun `검증 중 같은 경로에 새 파일이 생겨도 새 파일과 그 MediaStore 항목은 남는다`() {
        val e = renv()
        val b = randomBytes(500, 811)
        val sha = com.pixelrelay.core.Hashing.sha256Hex(b)
        val f = java.io.File(e.dir, "a.jpg").also { it.writeBytes(b) }
        val fresh = randomBytes(400, 812)
        e.sink.afterQuarantine = { java.io.File(e.dir, "a.jpg").writeBytes(fresh) }     // 사용자가 같은 이름으로 새로 만듦
        assertEquals(com.pixelrelay.receiver.DeleteOutcome.DELETED, e.sink.deleteOwn(f.absolutePath, sha, 9L))
        assertTrue(java.io.File(e.dir, "a.jpg").readBytes().contentEquals(fresh))
        assertEquals(listOf(f.absolutePath), e.index.rescanned)                            // 행을 delete 하지 않고 재스캔만 한다(새 파일이 지워지지 않음)
        assertFalse(java.io.File(e.dir, ".trash/$sha").exists())
    }

    @Test
    fun `정상 삭제는 mediaId 로만 MediaStore 를 지우고 폴더 밖 경로는 거절`() {
        val e = renv()
        val b = randomBytes(500, 813)
        val sha = com.pixelrelay.core.Hashing.sha256Hex(b)
        val f = java.io.File(e.dir, "a.jpg").also { it.writeBytes(b) }
        assertEquals(com.pixelrelay.receiver.DeleteOutcome.DELETED, e.sink.deleteOwn(f.absolutePath, sha, 5L))
        assertFalse(f.exists()); assertEquals(listOf(f.absolutePath), e.index.rescanned)
        val out = java.io.File.createTempFile("pr_out", ".jpg").also { it.writeBytes(b) }
        try {
            assertEquals(com.pixelrelay.receiver.DeleteOutcome.REFUSED, e.sink.deleteOwn(out.absolutePath, sha, 6L))
            assertTrue(out.exists())
            // 하위 폴더도 거절
            val sub = java.io.File(e.dir, "sub").also { it.mkdirs() }
            val g = java.io.File(sub, "b.jpg").also { it.writeBytes(b) }
            assertEquals(com.pixelrelay.receiver.DeleteOutcome.REFUSED, e.sink.deleteOwn(g.absolutePath, sha, null))
            assertTrue(g.exists())
        } finally { out.delete() }
        assertEquals(com.pixelrelay.receiver.DeleteOutcome.GONE, e.sink.deleteOwn(f.absolutePath, sha, null))
    }

    // ---- must 6: 복구 ----
    @Test
    fun `삭제 진행 중으로 남은 항목은 파일이 있으면 지우고 없으면 확정한다`() = runBlocking {
        val e = renv()
        val s1 = e.receiveWhole(randomBytes(900, 814), "a.jpg")
        val s2 = e.receiveWhole(randomBytes(900, 815), "b.jpg")
        e.ledger.transition(s1, RecvState.DELETING); e.ledger.transition(s2, RecvState.DELETING)
        java.io.File(e.ledger.get(s2)!!.path!!).delete()                 // 두 번째는 이미 파일이 없는 채 죽은 경우
        val p1 = e.ledger.get(s1)!!.path!!
        // 포토 확인기는 삭제 진행 중 항목을 사라짐으로 오분류하지 않는다
        e.clock.advanceMin(10); e.confirmer.check(); e.clock.advanceMin(10); e.confirmer.check()
        assertEquals(RecvState.DELETING, e.ledger.get(s2)!!.stateEnum)
        CommandHandler(e.ledger, ReceiverConfigStore(e.meta), e.confirmer, e.clock, sink = e.sink).recoverDeleting()
        assertFalse(java.io.File(p1).exists())
        assertEquals(RecvState.USER_DELETED, e.ledger.get(s1)!!.stateEnum)
        assertEquals(RecvState.USER_DELETED, e.ledger.get(s2)!!.stateEnum)
    }

    // ---- should 7·8·9 ----
    private class ThrowDev : com.pixelrelay.receiver.CleanupDevice {
        var released = 0
        override fun accessibilityOn() = true
        override fun screenOn() = false
        override fun keyguardLocked() = false
        override fun openPhotos(): com.pixelrelay.core.PhotosOpen = throw IllegalStateException("x")
        override fun notifyManual() {}
        override fun wakeScreen(maxMs: Long) {}
        override fun releaseScreen() { released++ }
    }

    @Test
    fun `포토를 여는 중 예외가 나도 켠 화면 유지는 해제된다`() = runBlocking {
        val e = renv()
        com.pixelrelay.core.CleanupSession.reset()
        val dev = ThrowDev()
        val f = com.pixelrelay.receiver.CleanupFlow(e.ledger, e.confirmer, e.clock, dev, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job()))
        try { f.start(com.pixelrelay.receiver.CleanupTrigger.AUTO) } catch (ex: IllegalStateException) { }
        assertEquals(1, dev.released)
        com.pixelrelay.core.CleanupSession.reset()
    }

    @Test
    fun `홈 복귀는 새 요청이 없을 때만, 썸네일 지움 표시는 원본이 없다고 확인될 때만`() {
        assertTrue(com.pixelrelay.core.HomeReturnGuard.shouldGoHome(5L, 5L, 0L))
        assertFalse(com.pixelrelay.core.HomeReturnGuard.shouldGoHome(5L, 6L, 0L))      // 세대가 바뀜(새 요청이 시작·종료됨)
        assertFalse(com.pixelrelay.core.HomeReturnGuard.shouldGoHome(5L, 5L, 12L))     // 활성 요청 있음
        val P = com.pixelrelay.core.Presence.values()
        assertTrue(com.pixelrelay.core.ThumbVerdict.showGone(false, com.pixelrelay.core.Presence.MISSING))
        assertFalse(com.pixelrelay.core.ThumbVerdict.showGone(false, com.pixelrelay.core.Presence.UNKNOWN))
        assertFalse(com.pixelrelay.core.ThumbVerdict.showGone(false, com.pixelrelay.core.Presence.PRESENT))
        assertFalse(com.pixelrelay.core.ThumbVerdict.showGone(true, com.pixelrelay.core.Presence.MISSING))
        assertEquals(3, P.size)
    }

    // ---- 재검토 반영 ----
    @Test
    fun `격리 뒤 해시 읽기 중 예외가 나면 원래 이름으로 복구한다`() {
        val e = renv()
        val b = randomBytes(500, 820)
        val sha = com.pixelrelay.core.Hashing.sha256Hex(b)
        val f = java.io.File(e.dir, "a.jpg").also { it.writeBytes(b) }
        e.sink.afterQuarantine = { throw java.io.IOException("읽기 실패(시험)") }
        val out = e.sink.deleteOwn(f.absolutePath, sha, 3L)
        assertEquals(com.pixelrelay.receiver.DeleteOutcome.REFUSED, out)
        assertTrue(f.exists()); assertTrue(f.readBytes().contentEquals(b))
        assertFalse(java.io.File(e.dir, ".trash/$sha").exists())
        assertTrue(e.index.rescanned.isEmpty())
    }

    @Test
    fun `복구도 못 하면 PENDING 이라 장부는 DELETING 으로 남는다`() = runBlocking {
        val e = renv()
        val sha = e.receiveWhole(randomBytes(900, 821), "a.jpg")
        val pend = object : MediaSink by e.sink {
            override fun deleteOwn(path: String, sha: String, mediaId: Long?) = com.pixelrelay.receiver.DeleteOutcome.PENDING
        }
        val h = CommandHandler(e.ledger, ReceiverConfigStore(e.meta), e.confirmer, e.clock, sink = pend)
        assertFalse(h.handle(del(sha), remote = true).ok)
        assertEquals(RecvState.DELETING, e.ledger.get(sha)!!.stateEnum)
    }

    @Test
    fun `지금 보내기는 자동이 켜진 채 시작해도 수동 승인으로 기록되어 중간에 자동을 꺼도 이어 보낸다`() = runBlocking {
        val recv = renv()
        val e = senv()
        e.source.add("a.jpg", randomBytes(1000, 822), modifiedSec = 1000)
        e.source.add("b.jpg", randomBytes(1000, 823), modifiedSec = 1000)
        e.settings = SenderSettings(roleSetAtSec = 0)                  // 자동 켜짐
        val inner = CoreBackedPixelApi(recv)
        e.lanApi = object : PixelApi by inner {
            override suspend fun begin(sha: String, name: String, size: Long, takenAt: Long, mime: String) =
                inner.begin(sha, name, size, takenAt, mime).also { e.settings = e.settings.copy(autoSend = false) }
        }
        e.scanner.scan()                                                // 등록만(전송 전)
        e.engine.runOnce(forceNow = true)
        assertEquals(2, e.db.send().all().count { it.stateEnum == SendState.RECEIVED })
    }

    private class FailNotifyDev : com.pixelrelay.receiver.CleanupDevice {
        var released = 0; var closed = 0; var cancelled = 0
        override fun accessibilityOn() = true
        override fun screenOn() = false
        override fun keyguardLocked() = false
        override fun openPhotos() = com.pixelrelay.core.PhotosOpen.LINK
        override fun notifyManual() { throw IllegalStateException("알림 실패(시험)") }
        override fun wakeScreen(maxMs: Long) {}
        override fun releaseScreen() { released++ }
        override fun closePhotos(rid: Long) { closed++ }
        override fun cancelPendingHome() { cancelled++ }
    }

    @Test
    fun `알림 저장이 예외로 끝나도 켠 화면은 해제하고 포토를 닫으며 새 요청은 이전 홈 복귀를 취소한다`() = runBlocking {
        val e = renv()
        com.pixelrelay.core.CleanupSession.reset()
        val dev = FailNotifyDev()
        val f = com.pixelrelay.receiver.CleanupFlow(e.ledger, e.confirmer, e.clock, dev, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Job()), sleep = { e.clock.advance(it) })
        val run = f.start(com.pixelrelay.receiver.CleanupTrigger.AUTO)!!
        assertEquals(1, dev.cancelled)
        try { f.watch(run) } catch (ex: IllegalStateException) { }
        assertTrue(dev.released >= 1); assertEquals(1, dev.closed)
        com.pixelrelay.core.CleanupSession.reset()
    }

    @Test
    fun `부분 접근이면 빈 조회를 없음으로 보지 않는다`() {
        val P = com.pixelrelay.core.Presence.MISSING
        assertEquals(com.pixelrelay.core.Presence.UNKNOWN, com.pixelrelay.core.ThumbVerdict.presenceOf(P, false))
        assertEquals(P, com.pixelrelay.core.ThumbVerdict.presenceOf(P, true))
        assertEquals(com.pixelrelay.core.Presence.PRESENT, com.pixelrelay.core.ThumbVerdict.presenceOf(com.pixelrelay.core.Presence.PRESENT, false))
    }
}
