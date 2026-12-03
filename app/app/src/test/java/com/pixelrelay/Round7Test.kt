package com.pixelrelay

import com.pixelrelay.core.Hashing
import com.pixelrelay.core.HomeCard
import com.pixelrelay.core.LedgerItem
import com.pixelrelay.core.PhotoSelection
import com.pixelrelay.core.Reason
import com.pixelrelay.core.RecvState
import com.pixelrelay.core.RemoteCommand
import com.pixelrelay.core.SendState
import com.pixelrelay.core.SenderHomeInput
import com.pixelrelay.core.SenderHomeStatus
import com.pixelrelay.core.SenderSettings
import com.pixelrelay.core.Transitions
import com.pixelrelay.receiver.CommandHandler
import com.pixelrelay.receiver.ReceiverConfigStore
import com.pixelrelay.sender.ManualSendSet
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** 0.3.2: 픽셀에서 지우기 · 보내지 않기 · 자동 보내기 스위치. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeleteReceivedTest {
    private val envs = ArrayList<RecvEnv>()
    @After fun tearDown() { envs.forEach { runCatching { it.close() } } }

    private fun env() = RecvEnv().also { envs += it }
    private fun handler(e: RecvEnv) = CommandHandler(e.ledger, ReceiverConfigStore(e.meta), e.confirmer, e.clock, sink = e.sink)
    private fun del(vararg shas: String, id: String? = "d-1") = RemoteCommand(RemoteCommand.DELETE_RECEIVED, id = id, shas = shas.toList())

    @Test
    fun `PUBLISHED 이고 자기 폴더의 해시 일치 파일만 지우고 USER_DELETED 로 바꾼다`() = runBlocking {
        val e = env()
        val b = randomBytes(900, 701)
        val sha = e.receiveWhole(b, "a.jpg")
        val path = e.ledger.get(sha)!!.path!!
        assertTrue(File(path).exists())
        val r = handler(e).handle(del(sha), remote = true)
        assertTrue(r.message, r.ok); assertEquals(listOf(sha), r.shas)
        assertFalse(File(path).exists())
        assertEquals(RecvState.USER_DELETED, e.ledger.get(sha)!!.stateEnum)
        assertEquals(listOf(path), e.index.rescanned)                      // MediaStore 는 행 삭제가 아니라 원래 경로 재스캔으로 정리
    }

    @Test
    fun `PUBLISHED 가 아닌 항목은 지우지 않는다`() = runBlocking {
        val e = env()
        val sha = e.receiveWhole(randomBytes(900, 702), "a.jpg")
        val path = e.ledger.get(sha)!!.path!!
        e.ledger.transition(sha, RecvState.VANISHED_UNKNOWN)
        val r = handler(e).handle(del(sha), remote = true)
        assertFalse(r.ok)
        assertTrue(File(path).exists())
        assertEquals(RecvState.VANISHED_UNKNOWN, e.ledger.get(sha)!!.stateEnum)
        val sha2 = e.receiveWhole(randomBytes(900, 703), "b.jpg")
        val p2 = e.ledger.get(sha2)!!.path!!
        e.ledger.transition(sha2, RecvState.PHOTOS_CONFIRMED)
        assertFalse(handler(e).handle(del(sha2, id = "d-2"), remote = true).ok)
        assertTrue(File(p2).exists())
    }

    @Test
    fun `저장 폴더 밖 경로와 해시가 다른 파일은 지우지 않는다`() = runBlocking {
        val e = env()
        // 다른 폴더의 파일: 장부 경로를 폴더 밖으로 바꿔 놓은 경우
        val outside = File.createTempFile("pr_out", ".jpg").also { it.writeBytes(randomBytes(900, 704)) }
        try {
            val sha = e.receiveWhole(randomBytes(900, 705), "a.jpg")
            val own = e.ledger.get(sha)!!.path!!
            e.ledger.patch(sha) { it.copy(path = outside.absolutePath) }
            assertFalse(handler(e).handle(del(sha), remote = true).ok)
            assertTrue(outside.exists()); assertTrue(File(own).exists())
            assertEquals(RecvState.PUBLISHED, e.ledger.get(sha)!!.stateEnum)
            // 같은 폴더지만 내용이 다른(바뀐) 파일
            e.ledger.patch(sha) { it.copy(path = own) }
            File(own).writeBytes(randomBytes(900, 706))
            assertFalse(handler(e).handle(del(sha, id = "d-2"), remote = true).ok)
            assertTrue(File(own).exists())
            assertEquals(RecvState.PUBLISHED, e.ledger.get(sha)!!.stateEnum)
        } finally { outside.delete() }
    }

    @Test
    fun `장부에 없는 sha 나 형식 오류 sha 는 무시하고 있는 것만 지운다`() = runBlocking {
        val e = env()
        val sha = e.receiveWhole(randomBytes(900, 707), "a.jpg")
        val r = handler(e).handle(del("f".repeat(64), "../../x", sha), remote = true)
        assertTrue(r.ok); assertEquals(listOf(sha), r.shas)
        assertFalse(handler(e).handle(del("f".repeat(64), id = "d-9"), remote = true).ok)
    }

    @Test
    fun `commandId 가 없으면 거절하고 같은 commandId 는 한 번만 처리한다`() = runBlocking {
        val e = env()
        val sha = e.receiveWhole(randomBytes(900, 708), "a.jpg")
        val sha2 = e.receiveWhole(randomBytes(900, 709), "b.jpg")
        val h = handler(e)
        assertFalse(h.handle(del(sha, id = null), remote = true).ok)
        assertEquals(RecvState.PUBLISHED, e.ledger.get(sha)!!.stateEnum)
        assertTrue(h.handle(del(sha, id = "same"), remote = true).ok)
        val dup = h.handle(del(sha2, id = "same"), remote = true)
        assertFalse(dup.ok); assertEquals("이미 처리한 commandId", dup.message)
        assertEquals(RecvState.PUBLISHED, e.ledger.get(sha2)!!.stateEnum)
    }

    @Test
    fun `지운 항목의 드라이브 사본도 정리한다`() = runBlocking {
        val e = env()
        val b = randomBytes(900, 710)
        val sha = e.receiveWhole(b, "a.jpg")
        val f = e.drive.put(sha, "a.jpg", b)
        e.ledger.attachCopy(sha, f.id, 900)
        assertTrue(handler(e).handle(del(sha), remote = true).ok)
        assertTrue(e.ledger.copies(sha).isEmpty())
    }

    @Test
    fun `명령 JSON 은 shas 를 왕복하고 파괴적 명령이다`() {
        val c = del("a".repeat(64), "b".repeat(64))
        assertEquals(c, RemoteCommand.fromJson(c.toJson()))
        assertTrue(RemoteCommand.DELETE_RECEIVED in RemoteCommand.DESTRUCTIVE)
    }

    @Test
    fun `전이표 - PUBLISHED 에서만 USER_DELETED 가 되고 끝 상태, 보내는 쪽은 RECEIVED 에서 SKIPPED`() {
        for (s in RecvState.values()) {
            assertEquals("$s", s == RecvState.DELETING, Transitions.allowed(s, RecvState.USER_DELETED))
            assertFalse(Transitions.allowed(RecvState.USER_DELETED, s))
        }
        assertTrue(Transitions.allowed(SendState.RECEIVED, SendState.SKIPPED))
        assertFalse(Transitions.allowed(SendState.PHOTOS_CONFIRMED, SendState.SKIPPED))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UserSkipAndAutoSendTest {
    private val dbs = ArrayList<com.pixelrelay.core.db.AppDb>()
    private val recvs = ArrayList<RecvEnv>()
    @After fun tearDown() { dbs.forEach { runCatching { it.close() } }; recvs.forEach { runCatching { it.close() } } }
    private fun env() = SendEnv(TestDb.memory().also { dbs += it })

    @Test
    fun `보내지 않기는 WAITING 만 SKIPPED(보내지않음)로 하고 나머지 상태는 그대로`() = runBlocking {
        val e = env()
        val states = listOf("WAITING", "SENDING_LAN", "UPLOADING_DRIVE", "IN_DRIVE", "RECEIVED", "PHOTOS_CONFIRMED", "FAILED", "VANISHED_UNKNOWN")
        states.forEachIndexed { i, s -> e.ledger.register(mkEntry(state = s, sha = i.toString().repeat(64).take(64))) }
        val done = e.ledger.excludeWaiting(e.db.send().all().map { it.sha })
        assertEquals(1, done.size)
        val all = e.db.send().all().associateBy { it.state }
        assertEquals(Reason.USER_EXCLUDED, e.ledger.get(done[0])!!.reason)
        assertEquals(SendState.SKIPPED, e.ledger.get(done[0])!!.stateEnum)
        for (s in states.drop(1)) assertTrue(s, all.containsKey(s))
    }

    @Test
    fun `보내지 않은 항목은 엔진이 보내지 않는다`() = runBlocking {
        val recv = RecvEnv().also { recvs += it }
        val e = env()
        e.source.add("a.jpg", randomBytes(1000, 711), modifiedSec = 1000)
        e.settings = SenderSettings(roleSetAtSec = 0)
        e.scanner.scan()
        val sha = e.db.send().all().single().sha
        e.ledger.excludeWaiting(listOf(sha))
        val api = CoreBackedPixelApi(recv); e.lanApi = api
        e.engine.runOnce()
        assertEquals(0, api.beginCalls)
    }

    @Test
    fun `홈 카드 - 대기 숫자와 자동 보내기 꺼짐 문구`() {
        val on = SenderHomeInput(true, true, 0, false, 5, 0, 0, 0, 0, 0)
        assertEquals("QUEUED", SenderHomeStatus.decide(on).second.kind)
        val off = SenderHomeStatus.decide(on.copy(autoSendOff = true)).second
        assertEquals("5장 대기 · 자동 보내기 꺼짐", off.title)
        assertTrue(off.detail.contains("지금 보내기로 보냄"))
        // 대기가 없으면 꺼짐이어도 이 카드가 아니다
        assertFalse(SenderHomeStatus.decide(on.copy(waiting = 0, autoSendOff = true)).second.title.contains("자동 보내기 꺼짐"))
    }

    @Test
    fun `자동 보내기 켜짐 기본값에서는 엔진이 보낸다`() = runBlocking {
        val recv = RecvEnv().also { recvs += it }
        val e = env()
        e.source.add("a.jpg", randomBytes(1000, 712), modifiedSec = 1000)
        e.settings = SenderSettings(roleSetAtSec = 0)
        assertTrue(e.settings.autoSend)
        e.scanner.scan()
        e.lanApi = CoreBackedPixelApi(recv)
        e.engine.runOnce()
        assertEquals(SendState.RECEIVED, e.db.send().all().single().stateEnum)
    }

    @Test
    fun `자동 보내기 꺼짐이면 스캔은 등록하되 보내지 않고, 지금 보내기는 대기 전부를 보낸다`() = runBlocking {
        val recv = RecvEnv().also { recvs += it }
        val e = env()
        e.source.add("a.jpg", randomBytes(1000, 713), modifiedSec = 1000)
        e.source.add("b.jpg", randomBytes(1000, 714), modifiedSec = 1000)
        e.settings = SenderSettings(roleSetAtSec = 0, autoSend = false)
        val api = CoreBackedPixelApi(recv); e.lanApi = api
        e.engine.runOnce()
        assertEquals(2, e.db.send().all().count { it.stateEnum == SendState.WAITING })   // 등록됨
        assertEquals(0, api.beginCalls)                                                  // 안 보냄
        e.engine.runOnce()
        assertEquals(0, api.beginCalls)
        e.engine.runOnce(forceNow = true)                                                // 지금 보내기
        assertEquals(2, e.db.send().all().count { it.stateEnum == SendState.RECEIVED })
    }

    @Test
    fun `자동 보내기 꺼짐에서 선택한 사진만 보낸다`() = runBlocking {
        val recv = RecvEnv().also { recvs += it }
        val e = env()
        e.source.add("a.jpg", randomBytes(1000, 715), modifiedSec = 1000)
        e.source.add("b.jpg", randomBytes(1000, 716), modifiedSec = 1000)
        e.settings = SenderSettings(roleSetAtSec = 0, autoSend = false)
        val api = CoreBackedPixelApi(recv); e.lanApi = api
        e.engine.runOnce()
        val pick = e.db.send().all().first { it.name == "a.jpg" }
        ManualSendSet(e.meta).add(listOf(pick.sha))
        e.engine.runOnce()
        assertEquals(SendState.RECEIVED, e.ledger.get(pick.sha)!!.stateEnum)
        assertEquals(SendState.WAITING, e.db.send().all().first { it.name == "b.jpg" }.stateEnum)
        assertEquals(1, api.beginCalls)
        e.engine.runOnce()                                                                // 다음 실행에서 끝난 항목은 집합에서 빠진다
        assertTrue(ManualSendSet(e.meta).all().none { it == pick.sha })
    }

    @Test
    fun `동기화로 픽셀의 USER_DELETED 가 오면 이 폰은 SKIPPED(픽셀에서지움)가 된다`() = runBlocking {
        val e = env()
        e.ledger.register(mkEntry(state = "RECEIVED", sha = "1".repeat(64)))
        e.ledger.register(mkEntry(state = "WAITING", sha = "2".repeat(64)))
        e.sync.applyChanges(listOf(LedgerItem("1".repeat(64), "USER_DELETED", 10, 1), LedgerItem("2".repeat(64), "USER_DELETED", 11, 2)))
        val a = e.ledger.get("1".repeat(64))!!
        assertEquals(SendState.SKIPPED, a.stateEnum); assertEquals(Reason.USER_DELETED, a.reason)
        assertEquals(Reason.USER_DELETED, e.ledger.get("2".repeat(64))!!.reason)
        // 이미 포토 확인된 항목은 되돌리지 않는다
        e.ledger.register(mkEntry(state = "PHOTOS_CONFIRMED", sha = "3".repeat(64)))
        e.sync.applyChanges(listOf(LedgerItem("3".repeat(64), "USER_DELETED", 12, 3)))
        assertEquals(SendState.PHOTOS_CONFIRMED, e.ledger.get("3".repeat(64))!!.stateEnum)
    }

    @Test
    fun `선택 계획 - 상태별 대상과 제외 개수, 확인 문구`() {
        val l = listOf(
            mkEntry(state = "WAITING", sha = "a".repeat(64)), mkEntry(state = "RECEIVED", sha = "b".repeat(64)),
            mkEntry(state = "SENDING_LAN", sha = "c".repeat(64)), mkEntry(state = "PHOTOS_CONFIRMED", sha = "d".repeat(64)),
            mkEntry(state = "FAILED", sha = "e".repeat(64)),
        )
        val p = PhotoSelection.plan(l)
        assertEquals(listOf("a".repeat(64)), p.waiting); assertEquals(listOf("b".repeat(64)), p.received); assertEquals(3, p.ignored)
        assertTrue(p.canExclude && p.canSendSelected && p.canDeleteFromPixel)
        val q = PhotoSelection.plan(l.drop(2))
        assertFalse(q.canExclude || q.canSendSelected || q.canDeleteFromPixel)
        assertEquals("픽셀에서 3장을 지웁니다. 이미 구글 포토에 올라갔다면 포토에서는 지워지지 않으니 포토에서 직접 지우세요.", PhotoSelection.deleteConfirmText(3))
    }
}
