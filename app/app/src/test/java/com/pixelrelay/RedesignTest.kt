package com.pixelrelay

import com.pixelrelay.core.GB
import com.pixelrelay.core.HomeCard
import com.pixelrelay.core.PairQr
import com.pixelrelay.core.PairQrResult
import com.pixelrelay.core.PairedDevice
import com.pixelrelay.core.PhotoBadge
import com.pixelrelay.core.PhotoBadges
import com.pixelrelay.core.PhotoFilter
import com.pixelrelay.core.PhotoStage
import com.pixelrelay.core.Pipeline
import com.pixelrelay.core.PixelOnline
import com.pixelrelay.core.Proto
import com.pixelrelay.core.Readiness
import com.pixelrelay.core.Reason
import com.pixelrelay.core.ReceiverHomeInput
import com.pixelrelay.core.ReceiverHomeStatus
import com.pixelrelay.core.ReceiverStatusKind
import com.pixelrelay.core.SendState
import com.pixelrelay.core.SenderHomeInput
import com.pixelrelay.core.SenderHomeStatus
import com.pixelrelay.core.SenderStatusKind
import com.pixelrelay.core.SpaceBar
import com.pixelrelay.core.Stages
import com.pixelrelay.core.StepKind
import com.pixelrelay.core.Tone
import com.pixelrelay.core.WizardProgress
import com.pixelrelay.core.WizardSteps
import com.pixelrelay.core.db.SendEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.3.0 화면 개편의 순수 규칙(설계서 20절). */
class RedesignTest {
    private fun e(sha: String, state: SendState, reason: String? = null, created: Long = 100, taken: Long = 0) = SendEntry(
        sha = sha, mediaId = 1, uri = "content://x/$sha", name = "$sha.jpg", size = 1000, takenAt = taken, mime = "image/jpeg",
        relPath = "DCIM/Camera/", isVideo = false, state = state.name, reason = reason, createdAt = created, stateAt = created,
    )

    private fun input(
        paired: Boolean = true, online: Boolean = true, sending: Int = 0, drive: Boolean = false, waiting: Int = 0,
        space: Int = 0, net: Int = 0, scan: Int = 0, done: Int = 0, total: Int = 0,
    ) = SenderHomeInput(paired, online, sending, drive, waiting, space, net, scan, done, total)

    // ---------- 보내는 폰 홈 상태 카드 ----------

    @Test fun `짝짓기 안 됨이 가장 우선`() {
        val (k, c) = SenderHomeStatus.decide(input(paired = false, sending = 5, waiting = 3))
        assertEquals(SenderStatusKind.NOT_PAIRED, k)
        assertEquals(Tone.AMBER, c.tone)
    }

    @Test fun `보내는 중은 x 나누기 y 와 진행 막대`() {
        val (k, c) = SenderHomeStatus.decide(input(sending = 2, done = 412, total = 625))
        assertEquals(SenderStatusKind.SENDING, k)
        assertEquals("보내는 중 412 / 625", c.title)
        assertEquals(412f / 625f, c.progress!!, 0.0001f)
        assertEquals("집 와이파이로 보내는 중", c.detail)
        assertEquals("구글 드라이브로 보내는 중", SenderHomeStatus.decide(input(sending = 1, drive = true, total = 1)).second.detail)
    }

    @Test fun `보내는 중이면 연결 상태가 오래돼도 보내는 중을 보인다`() {
        assertEquals(SenderStatusKind.SENDING, SenderHomeStatus.decide(input(online = false, sending = 1, total = 1)).first)
    }

    @Test fun `픽셀 연결 안 됨이 공간 부족과 대기보다 먼저`() {
        assertEquals(SenderStatusKind.PIXEL_OFFLINE, SenderHomeStatus.decide(input(online = false, waiting = 3, space = 3)).first)
    }

    @Test fun `픽셀 공간 부족 다음 와이파이 대기 다음 보낼 차례 다음 확인 중 다음 모두 올라감`() {
        assertEquals(SenderStatusKind.PIXEL_FULL, SenderHomeStatus.decide(input(waiting = 5, space = 5, net = 0)).first)
        assertEquals(SenderStatusKind.WAIT_WIFI, SenderHomeStatus.decide(input(waiting = 5, net = 5)).first)
        assertEquals(SenderStatusKind.QUEUED, SenderHomeStatus.decide(input(waiting = 5)).first)
        assertEquals(SenderStatusKind.SCANNING, SenderHomeStatus.decide(input(scan = 9)).first)
        val (k, c) = SenderHomeStatus.decide(input())
        assertEquals(SenderStatusKind.ALL_DONE, k)
        assertEquals("모두 올라감 ✓", c.title)
        assertEquals(Tone.GREEN, c.tone)
    }

    @Test fun `공간 부족이 와이파이 대기보다 먼저`() {
        assertEquals(SenderStatusKind.PIXEL_FULL, SenderHomeStatus.decide(input(waiting = 8, space = 3, net = 5)).first)
    }

    @Test fun `장부에서 홈 입력 뽑기 - 이번 묶음 진행과 시험 파일 제외`() {
        val list = listOf(
            e("a", SendState.RECEIVED, created = 90),          // 이번 묶음 이전에 끝난 것(묶음 밖)
            e("b", SendState.RECEIVED, created = 110),
            e("c", SendState.PHOTOS_CONFIRMED, created = 120),
            e("d", SendState.SENDING_LAN, created = 100),
            e("f", SendState.WAITING, reason = Reason.PIXEL_SPACE, created = 130),
            e("g", SendState.WAITING, reason = Reason.NETWORK, created = 131),
            e("mtrial", SendState.WAITING, created = 140),     // m 으로 시작하는 시험 파일은 뺀다
        )
        val i = SenderHomeInput.from(list, paired = true, pixelOnline = true, scanPending = 7)
        assertEquals(1, i.sending)
        assertEquals(2, i.waiting)
        assertEquals(1, i.pixelSpaceWaiting)
        assertEquals(1, i.networkWaiting)
        assertEquals(2, i.batchDone)        // b, c (a 는 묶음 시작 시각 100 보다 먼저 등록됨)
        assertEquals(5, i.batchTotal)       // 열린 3 + 끝난 2
        assertEquals(7, i.scanPending)
    }

    @Test fun `끝난 것만 있으면 묶음은 비어 있다`() {
        val i = SenderHomeInput.from(listOf(e("a", SendState.PHOTOS_CONFIRMED)), true, true, 0)
        assertEquals(0, i.batchTotal)
        assertEquals(SenderStatusKind.ALL_DONE, SenderHomeStatus.decide(i).first)
    }

    @Test fun `픽셀 소식이 40분 넘으면 연결 안 됨`() {
        val now = 10_000_000L
        assertTrue(PixelOnline.isOnline(now - 60_000, now))
        assertFalse(PixelOnline.isOnline(now - PixelOnline.FRESH_MS - 1, now))
        assertFalse(PixelOnline.isOnline(null, now))
        assertFalse(PixelOnline.isOnline(0L, now))
    }

    @Test fun `모두 올라감은 미확인 문제 대기가 하나도 없을 때만`() {
        fun i(atPixel: Int = 0, problems: Int = 0, resend: Int = 0) = SenderHomeInput(true, true, 0, false, 0, 0, 0, 0, 0, 0, atPixel = atPixel, problems = problems, resendPending = resend)
        assertEquals(SenderStatusKind.AT_PIXEL, SenderHomeStatus.decide(i(atPixel = 4)).first)
        assertEquals("픽셀에 도착 4장 · 포토 확인 전", SenderHomeStatus.decide(i(atPixel = 4)).second.title)
        assertEquals(SenderStatusKind.NEEDS_CHECK, SenderHomeStatus.decide(i(problems = 2)).first)
        assertEquals("확인 필요 2장", SenderHomeStatus.decide(i(problems = 2)).second.title)
        assertEquals(SenderStatusKind.RESEND_WAIT, SenderHomeStatus.decide(i(resend = 1)).first)
        assertEquals(SenderStatusKind.NEEDS_CHECK, SenderHomeStatus.decide(i(atPixel = 4, problems = 1)).first)
        assertEquals(SenderStatusKind.RESEND_WAIT, SenderHomeStatus.decide(i(atPixel = 4, problems = 1, resend = 1)).first)
        assertEquals(SenderStatusKind.ALL_DONE, SenderHomeStatus.decide(i()).first)
    }

    @Test fun `장부에 도착 실패 원인불명 재전송만 남아도 모두 올라감이 아니다`() {
        fun kind(vararg st: SendState) = SenderHomeStatus.decide(SenderHomeInput.from(st.mapIndexed { n, x -> e("s$n", x) }, true, true, 0)).first
        assertEquals(SenderStatusKind.AT_PIXEL, kind(SendState.RECEIVED, SendState.PHOTOS_CONFIRMED))
        assertEquals(SenderStatusKind.NEEDS_CHECK, kind(SendState.FAILED, SendState.PHOTOS_CONFIRMED))
        assertEquals(SenderStatusKind.NEEDS_CHECK, kind(SendState.VANISHED_UNKNOWN))
        assertEquals(SenderStatusKind.RESEND_WAIT, kind(SendState.RESEND_PENDING))
        assertEquals(SenderStatusKind.NEEDS_CHECK, kind(SendState.RECEIVED, SendState.FAILED))
        assertEquals(SenderStatusKind.ALL_DONE, kind(SendState.PHOTOS_CONFIRMED, SendState.SKIPPED))
    }

    // ---------- 상태 -> 단계 · 배지 · 필터 ----------

    @Test fun `상태에서 단계 대응`() {
        assertEquals(PhotoStage.PHONE, Stages.of("WAITING"))
        assertEquals(PhotoStage.PHONE, Stages.of("SENDING_LAN"))
        assertEquals(PhotoStage.PHONE, Stages.of("UPLOADING_DRIVE"))
        assertEquals(PhotoStage.PHONE, Stages.of("IN_DRIVE"))
        assertEquals(PhotoStage.PHONE, Stages.of("RESEND_PENDING"))
        assertEquals(PhotoStage.PIXEL, Stages.of("RECEIVED"))
        assertEquals(PhotoStage.PHOTOS, Stages.of("PHOTOS_CONFIRMED"))
        assertEquals(PhotoStage.PROBLEM, Stages.of("VANISHED_UNKNOWN"))
        assertEquals(PhotoStage.PROBLEM, Stages.of("FAILED"))
        assertEquals(PhotoStage.HIDDEN, Stages.of("SKIPPED"))
        // 모든 상태에 대응이 있다(빠진 상태가 없다)
        SendState.values().forEach { assertNotNull(Stages.of(it.name)) }
    }

    @Test fun `배지 모양은 시안과 같다`() {
        assertEquals("…" to Tone.GRAY, PhotoBadges.of("WAITING")!!.let { it.glyph to it.tone })
        assertEquals("↑" to Tone.BLUE, PhotoBadges.of("SENDING_LAN")!!.let { it.glyph to it.tone })
        assertEquals("●" to Tone.TEAL, PhotoBadges.of("RECEIVED")!!.let { it.glyph to it.tone })
        assertEquals("✔" to Tone.GREEN, PhotoBadges.of("PHOTOS_CONFIRMED")!!.let { it.glyph to it.tone })
        assertEquals("!" to Tone.RED, PhotoBadges.of("FAILED")!!.let { it.glyph to it.tone })
        assertEquals(PhotoBadge.PROBLEM, PhotoBadges.of("VANISHED_UNKNOWN"))
        assertNull(PhotoBadges.of("SKIPPED"))
    }

    @Test fun `필터 개수와 일치`() {
        val states = listOf("WAITING", "WAITING", "SENDING_LAN", "IN_DRIVE", "RECEIVED", "PHOTOS_CONFIRMED", "PHOTOS_CONFIRMED", "PHOTOS_CONFIRMED", "FAILED", "VANISHED_UNKNOWN", "SKIPPED")
        val c = PhotoFilter.counts(states)
        assertEquals(10, c[PhotoFilter.ALL])        // 건너뜀은 전체에도 안 센다
        assertEquals(4, c[PhotoFilter.WAITING])
        assertEquals(1, c[PhotoFilter.PIXEL])
        assertEquals(3, c[PhotoFilter.UPLOADED])
        assertEquals(2, c[PhotoFilter.PROBLEM])
    }

    @Test fun `3단계 줄 개수와 연결 표시`() {
        val states = List(3) { "WAITING" } + List(2) { "RECEIVED" } + List(5) { "PHOTOS_CONFIRMED" } + listOf("SKIPPED", "FAILED")
        val steps = Pipeline.steps(states, true, "15GB")
        assertEquals(listOf("이 폰", "픽셀", "구글 포토"), steps.map { it.title })
        assertEquals(listOf(3, 2, 5), steps.map { it.count })
        assertEquals("연결됨 · 남은 공간 15GB", steps[1].detail)
        assertEquals("연결 안 됨", Pipeline.steps(states, false, "15GB")[1].detail)
        assertEquals(Tone.GRAY, Pipeline.steps(states, false, null)[1].tone)
    }

    // ---------- 받는 픽셀 ----------

    private fun ago(t: Long, n: Long) = "${(n - t) / 1000}초 전"
    private fun fb(b: Long) = "${b / GB}GB"

    @Test fun `픽셀 홈 우선순위 - 공간 부족 받는 중 올리는 중 모두 정리됨`() {
        val now = 1_000_000L
        fun d(i: ReceiverHomeInput) = ReceiverHomeStatus.decide(i, now, ::fb, ::ago)
        assertEquals(ReceiverStatusKind.LOW_SPACE, d(ReceiverHomeInput(3, 5, 2 * GB, now)).first)
        assertEquals(ReceiverStatusKind.RECEIVING, d(ReceiverHomeInput(3, 5, 20 * GB, now)).first)
        val (k, c) = d(ReceiverHomeInput(0, 39, 15 * GB, now - 120_000))
        assertEquals(ReceiverStatusKind.UPLOADING, k)
        assertEquals("포토에 올리는 중 39장", c.title)
        assertTrue(c.detail.contains("120초 전"))
        val (k2, c2) = d(ReceiverHomeInput(0, 0, 15 * GB, 0))
        assertEquals(ReceiverStatusKind.ALL_CLEAN, k2)
        assertEquals("모두 정리됨 ✓", c2.title)
    }

    @Test fun `남은 공간 막대`() {
        assertEquals(0.5f, SpaceBar.fraction(8, 16), 0.0001f)
        assertEquals(0f, SpaceBar.fraction(5, 0), 0f)
        assertEquals(1f, SpaceBar.fraction(20, 16), 0f)
        assertEquals(Tone.AMBER, SpaceBar.tone(5 * GB))
        assertEquals(Tone.TEAL, SpaceBar.tone(7 * GB))
        assertEquals("6GB 아래로 내려가면 올라간 사진을 자동으로 비웁니다. 도착 1시간 뒤부터는 공간이 넉넉해도 2시간마다 자동 확인합니다", SpaceBar.hint())
    }

    @Test fun `준비 상태는 기존 받기 마법사 단계를 그대로 쓴다`() {
        val steps = WizardSteps.forRole("receiver")
        val auto = steps.filter { it.kind == StepKind.AUTO }.associate { it.id to true }
        val manualNone = WizardProgress(auto, emptySet())
        val items = Readiness.items("receiver", manualNone)
        assertEquals(steps.map { it.id }, items.map { it.step.id })
        // 자동 단계는 모두 됨, 수동 단계는 체크 전이라 미완료
        assertEquals(steps.count { it.kind == StepKind.MANUAL }, Readiness.undone(items))
        val one = steps.first { it.kind == StepKind.MANUAL }
        val items2 = Readiness.items("receiver", WizardProgress(auto, setOf(one.id)))
        assertEquals(Readiness.undone(items) - 1, Readiness.undone(items2))
        assertTrue(items2.first { it.step.id == one.id }.done)
    }

    // ---------- QR ----------

    @Test fun `QR 만들기와 읽기 왕복`() {
        val text = PairQr.build("192.168.0.12", Proto.PORT, "482931", "Pixel 1")
        assertTrue(text.startsWith("pixelrelay://pair?"))
        val r = PairQr.parse(text, Proto.PORT) as PairQrResult.Ok
        assertEquals("192.168.0.12", r.data.host)
        assertEquals(Proto.PORT, r.data.port)
        assertEquals("482931", r.data.code)
        assertEquals("Pixel 1", r.data.name)
    }

    @Test fun `한글 이름도 왕복`() {
        val r = PairQr.parse(PairQr.build("10.0.0.5", 47321, "000123", "거실 픽셀"), 47321) as PairQrResult.Ok
        assertEquals("거실 픽셀", r.data.name)
        assertEquals("000123", r.data.code)
    }

    private fun bad(text: String, port: Int? = null) = assertTrue("거절돼야 함: $text", PairQr.parse(text, port) is PairQrResult.Invalid)

    @Test fun `필드 누락은 거절`() {
        bad("pixelrelay://pair?p=47321&c=482931&n=a")                 // h 없음
        bad("pixelrelay://pair?h=192.168.0.2&c=482931&n=a")           // p 없음
        bad("pixelrelay://pair?h=192.168.0.2&p=47321&n=a")            // c 없음
        bad("pixelrelay://pair?h=&p=47321&c=482931")                  // 빈 값
        bad("pixelrelay://pair")
        bad("pixelrelay://pair?")
    }

    @Test fun `이름이 없으면 기본 이름`() {
        val r = PairQr.parse("pixelrelay://pair?h=192.168.0.2&p=47321&c=482931") as PairQrResult.Ok
        assertEquals(PairQr.DEFAULT_NAME, r.data.name)
    }

    @Test fun `잘못된 포트와 코드 길이는 거절`() {
        bad("pixelrelay://pair?h=192.168.0.2&p=0&c=482931")
        bad("pixelrelay://pair?h=192.168.0.2&p=70000&c=482931")
        bad("pixelrelay://pair?h=192.168.0.2&p=abc&c=482931")
        bad("pixelrelay://pair?h=192.168.0.2&p=-1&c=482931")
        bad("pixelrelay://pair?h=192.168.0.2&p=47321&c=12345")
        bad("pixelrelay://pair?h=192.168.0.2&p=47321&c=1234567")
        bad("pixelrelay://pair?h=192.168.0.2&p=47321&c=12a456")
        bad("pixelrelay://pair?h=192.168.0.2&p=12345&c=482931", port = Proto.PORT)   // 앱이 쓰는 포트와 다름
    }

    @Test fun `다른 스킴과 모양은 거절`() {
        bad("https://pair?h=192.168.0.2&p=47321&c=482931")
        bad("http://192.168.0.2:47321/pair?c=482931")
        bad("pixelrelay://other?h=192.168.0.2&p=47321&c=482931")
        bad("PIXELRELAY://pair?h=192.168.0.2&p=47321&c=482931")
        bad("hello")
        bad("")
        bad("pixelrelay://pair?h=192.168.0.2&h=192.168.0.3&p=47321&c=482931")   // 같은 이름 두 번
    }

    @Test fun `집 와이파이 주소가 아니면 거절`() {
        bad("pixelrelay://pair?h=8.8.8.8&p=47321&c=482931")
        bad("pixelrelay://pair?h=evil.example.com&p=47321&c=482931")
        bad("pixelrelay://pair?h=192.168.0.999&p=47321&c=482931")
        bad("pixelrelay://pair?h=172.32.0.1&p=47321&c=482931")
        bad("pixelrelay://pair?h=192.168.0&p=47321&c=482931")
        assertTrue(PairQr.isPrivateIpv4("10.1.2.3"))
        assertTrue(PairQr.isPrivateIpv4("172.16.0.1"))
        assertTrue(PairQr.isPrivateIpv4("172.31.255.255"))
        assertTrue(PairQr.isPrivateIpv4("192.168.1.1"))
    }

    @Test fun `긴 글은 거절하고 이름은 40자로 자른다`() {
        bad("pixelrelay://pair?h=192.168.0.2&p=47321&c=482931&n=" + "a".repeat(700))
        val r = PairQr.parse(PairQr.build("192.168.0.2", 47321, "482931", "가".repeat(100))) as PairQrResult.Ok
        assertEquals(40, r.data.name.length)
    }

    @Test fun `6자리 숫자는 세 자리씩 띄운다`() {
        assertEquals("482 931", PairQr.spaced("482931"))
        assertEquals("000 123", PairQr.spaced("000123"))
        assertEquals("12", PairQr.spaced("12"))
    }

    @Test fun `짝지은 폰 목록 저장 형식`() {
        val s = PairedDevice.encode("Pixel|7\n", 1234L)
        val d = PairedDevice.decode(s)!!
        assertEquals(1234L, d.pairedAtMs)
        assertEquals("Pixel 7", d.name)
        assertNull(PairedDevice.decode("깨진값"))
        assertNull(PairedDevice.decode("abc|이름"))
    }

    @Test fun `홈 카드 값 객체 기본값`() {
        val c = HomeCard("X", "t", "d", Tone.BLUE)
        assertNull(c.progress)
    }
}
