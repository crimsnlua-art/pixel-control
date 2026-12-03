package com.pixelrelay

import com.pixelrelay.core.CleanupKeys
import com.pixelrelay.core.CleanupResult
import com.pixelrelay.core.CleanupSession
import com.pixelrelay.core.PhotosOpen
import com.pixelrelay.core.ScreenPlan
import com.pixelrelay.core.SessionPoller
import com.pixelrelay.receiver.CleanupDevice
import com.pixelrelay.receiver.CleanupFlow
import com.pixelrelay.receiver.CleanupTrigger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 0.3.2: 화면 꺼짐 처리와 세션 중 주기 검사. */
class ScreenPlanTest {
    @Test fun `화면 켜짐은 그대로 실행`() { assertEquals(ScreenPlan.RUN, ScreenPlan.decide(true, false)); assertEquals(ScreenPlan.RUN, ScreenPlan.decide(true, true)) }
    @Test fun `꺼짐과 잠금 없음은 켜고 실행`() = assertEquals(ScreenPlan.WAKE_AND_RUN, ScreenPlan.decide(false, false))
    @Test fun `꺼짐과 잠금 있음은 알림`() = assertEquals(ScreenPlan.NOTIFY, ScreenPlan.decide(false, true))
}

class SessionPollerTest {
    @Test
    fun `활성 요청이 있는 동안만 1초마다 검사한다`() = runBlocking {
        val active = longArrayOf(0, 0, 7, 7, 7, 0, 0)     // 틱마다 활성 id
        var tick = 0
        val checked = ArrayList<Long>()
        val sleeps = ArrayList<Long>()
        SessionPoller.run(
            activeId = { active[tick] },
            check = { checked += it },
            sleep = { sleeps += it; tick++ },
            cont = { tick < active.size },
        )
        assertEquals(listOf(7L, 7L, 7L), checked)           // 시작 전·종료 후에는 검사하지 않음
        assertTrue(sleeps.all { it == 1_000L }); assertEquals(active.size, sleeps.size)
    }

    @Test
    fun `검사 중 예외가 나도 주기는 계속된다`() = runBlocking {
        var tick = 0; var calls = 0
        SessionPoller.run({ 1L }, { calls++; throw IllegalStateException("x") }, { tick++ }, { tick < 3 })
        assertEquals(3, calls)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CleanupWakeFlowTest {
    private lateinit var env: RecvEnv

    private class Dev(var screen: Boolean, var locked: Boolean) : CleanupDevice {
        var opened = 0; var notified = 0; var woke = 0; var released = 0; var closed = 0
        override fun accessibilityOn() = true
        override fun screenOn() = screen
        override fun keyguardLocked() = locked
        override fun openPhotos(): PhotosOpen { opened++; return PhotosOpen.LINK }
        override fun notifyManual() { notified++ }
        override fun wakeScreen(maxMs: Long) { woke++ }
        override fun releaseScreen() { released++ }
        override fun closePhotos(rid: Long) { closed++ }
    }

    @Before fun setUp() { env = RecvEnv(); CleanupSession.reset() }
    @After fun tearDown() { env.close(); CleanupSession.reset() }

    private fun flow(dev: Dev) = CleanupFlow(env.ledger, env.confirmer, env.clock, dev, CoroutineScope(Job()), sleep = { env.clock.advance(it) })

    @Test
    fun `화면 꺼짐과 잠금 없음이면 화면을 켜고 열고 눌린 뒤 해제하고 포토를 닫는다`() = runBlocking {
        val dev = Dev(screen = false, locked = false)
        val f = flow(dev)
        val run = f.start(CleanupTrigger.AUTO)!!
        assertEquals(1, dev.woke); assertEquals(1, dev.opened); assertEquals(0, dev.notified)
        assertTrue(run.wokeScreen)
        CleanupSession.noteSeen(run.id, env.clock.nowMs())
        assertTrue(f.performPress(run.id) { true })
        f.watch(run)
        assertEquals(CleanupResult.PRESSED, env.ledger.getString(CleanupKeys.RESULT))
        assertEquals(1, dev.released); assertEquals(1, dev.closed); assertEquals(0, dev.notified)
    }

    @Test
    fun `화면 꺼짐과 잠금 있음이면 켜지 않고 알림만`() = runBlocking {
        val dev = Dev(screen = false, locked = true)
        assertNull(flow(dev).start(CleanupTrigger.REMOTE))
        assertEquals(CleanupResult.NOTIFIED, env.ledger.getString(CleanupKeys.RESULT))
        assertEquals(0, dev.woke); assertEquals(0, dev.opened); assertEquals(1, dev.notified)
    }

    @Test
    fun `화면이 켜져 있으면 켜지도 해제하지도 않는다`() = runBlocking {
        val dev = Dev(screen = true, locked = true)
        val f = flow(dev)
        val run = f.start(CleanupTrigger.AUTO)!!
        assertFalse(run.wokeScreen); assertEquals(0, dev.woke)
        CleanupSession.noteSeen(run.id, env.clock.nowMs())
        f.performPress(run.id) { true }; f.watch(run)
        assertEquals(0, dev.released); assertEquals(0, dev.closed)
    }

    @Test
    fun `켠 화면에서 포토가 안 보이면 알림으로 대신하고 화면 유지를 해제한다`() = runBlocking {
        val dev = Dev(screen = false, locked = false)
        val f = flow(dev)
        val run = f.start(CleanupTrigger.AUTO)!!
        f.watch(run)
        assertEquals(CleanupResult.NOTIFIED, env.ledger.getString(CleanupKeys.RESULT))
        assertEquals(1, dev.released)
    }
}
