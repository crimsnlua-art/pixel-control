package com.pixelrelay.core

import com.pixelrelay.core.db.SendEntry
import com.pixelrelay.receiver.StatusBuilder

/**
 * 0.3.0 화면 개편의 순수 규칙(설계서 20절). 화면은 이 결과를 그리기만 한다.
 */

/** 카드·배지 색 계열. 실제 색은 ui/Theme.kt. */
enum class Tone { BLUE, TEAL, GREEN, AMBER, RED, GRAY }

fun fmtCount(n: Int): String = String.format(java.util.Locale.US, "%,d", n)

// ---------------- 보내는 폰: 사진 한 장의 단계·배지·필터 ----------------

/** 사진이 지금 어디까지 갔는지(이 폰 → 픽셀 → 구글 포토). HIDDEN = 건너뜀(화면 목록·개수에서 뺀다). */
enum class PhotoStage { PHONE, PIXEL, PHOTOS, PROBLEM, HIDDEN }

object Stages {
    fun of(state: String): PhotoStage = when (state) {
        SendState.WAITING.name, SendState.SENDING_LAN.name, SendState.UPLOADING_DRIVE.name,
        SendState.IN_DRIVE.name, SendState.RESEND_PENDING.name -> PhotoStage.PHONE
        SendState.RECEIVED.name -> PhotoStage.PIXEL
        SendState.PHOTOS_CONFIRMED.name -> PhotoStage.PHOTOS
        SendState.VANISHED_UNKNOWN.name, SendState.FAILED.name -> PhotoStage.PROBLEM
        else -> PhotoStage.HIDDEN
    }
}

/** 사진 오른쪽 아래 표시: 회색 … 대기 / 파랑 ↑ 보내는 중 / 청록 ● 픽셀 도착 / 초록 ✔ 포토 올라감 / 빨강 ! 실패·원인 불명. */
enum class PhotoBadge(val glyph: String, val tone: Tone, val label: String) {
    PENDING("…", Tone.GRAY, "대기"),
    SENDING("↑", Tone.BLUE, "보내는 중"),
    AT_PIXEL("●", Tone.TEAL, "픽셀 도착"),
    UPLOADED("✔", Tone.GREEN, "포토 올라감"),
    PROBLEM("!", Tone.RED, "문제"),
}

object PhotoBadges {
    /** 건너뜀 등 목록에 안 보이는 상태는 null. */
    fun of(state: String): PhotoBadge? = when (state) {
        SendState.WAITING.name, SendState.RESEND_PENDING.name -> PhotoBadge.PENDING
        // 드라이브에 올라가 픽셀이 가져가길 기다리는 것도 아직 오가는 중
        SendState.SENDING_LAN.name, SendState.UPLOADING_DRIVE.name, SendState.IN_DRIVE.name -> PhotoBadge.SENDING
        SendState.RECEIVED.name -> PhotoBadge.AT_PIXEL
        SendState.PHOTOS_CONFIRMED.name -> PhotoBadge.UPLOADED
        SendState.VANISHED_UNKNOWN.name, SendState.FAILED.name -> PhotoBadge.PROBLEM
        else -> null
    }

    /** 사진을 눌렀을 때 보이는 한 줄 상태 설명. */
    fun explain(state: String, reason: String?): String = when (state) {
        SendState.WAITING.name -> "아직 보내지 않았습니다." + (reason?.let { " (${it})" } ?: "")
        SendState.SENDING_LAN.name -> "집 와이파이로 픽셀에 보내는 중입니다."
        SendState.UPLOADING_DRIVE.name -> "구글 드라이브에 올리는 중입니다."
        SendState.IN_DRIVE.name -> "드라이브에 올렸습니다. 픽셀이 가져가길 기다립니다."
        SendState.RESEND_PENDING.name -> "다시 보내기를 요청했습니다. 픽셀이 확인하길 기다립니다."
        SendState.RECEIVED.name -> "픽셀에 도착했습니다. 포토 업로드 여부는 픽셀 공간 확보 때 확인되어 '올라감'으로 바뀝니다."
        SendState.PHOTOS_CONFIRMED.name -> "구글 포토에 원본으로 올라갔습니다."
        SendState.VANISHED_UNKNOWN.name -> "픽셀에서 이유 없이 사라졌습니다. 포토에 올라갔는지 확인한 뒤 확정하거나 다시 보내세요."
        SendState.FAILED.name -> "보내지 못했습니다." + (reason?.let { " (${it})" } ?: "")
        else -> state
    }
}

/** 사진 탭 위쪽 필터 칩. */
enum class PhotoFilter(val label: String) {
    ALL("전체"), WAITING("대기"), PIXEL("픽셀"), UPLOADED("올라감"), PROBLEM("문제");

    fun matches(state: String): Boolean {
        val b = PhotoBadges.of(state) ?: return false
        return when (this) {
            ALL -> true
            WAITING -> b == PhotoBadge.PENDING || b == PhotoBadge.SENDING
            PIXEL -> b == PhotoBadge.AT_PIXEL
            UPLOADED -> b == PhotoBadge.UPLOADED
            PROBLEM -> b == PhotoBadge.PROBLEM
        }
    }

    companion object {
        /** 필터별 개수. */
        fun counts(states: List<String>): Map<PhotoFilter, Int> = values().associateWith { f -> states.count { f.matches(it) } }
    }
}

// ---------------- 보내는 폰: 홈 상태 카드 ----------------

enum class SenderStatusKind { NOT_PAIRED, SENDING, PIXEL_OFFLINE, PIXEL_FULL, WAIT_WIFI, QUEUED, IN_DRIVE_WAIT, RESEND_WAIT, NEEDS_CHECK, SCANNING, AT_PIXEL, ALL_DONE }

data class HomeCard(
    val kind: String,
    val title: String,
    val detail: String,
    val tone: Tone,
    /** 0..1, null = 진행 막대 없음 */
    val progress: Float? = null,
)

/** 홈 카드 입력(장부·연결 상태에서 뽑은 숫자). */
data class SenderHomeInput(
    val paired: Boolean,
    /** 최근에 픽셀 소식을 받았는가 */
    val pixelOnline: Boolean,
    val sending: Int,
    val sendingViaDrive: Boolean,
    val waiting: Int,
    val pixelSpaceWaiting: Int,
    val networkWaiting: Int,
    val scanPending: Int,
    /** 이번 묶음에서 이미 픽셀에 도착한 수와 전체 수(진행 막대용) */
    val batchDone: Int,
    val batchTotal: Int,
    /** 픽셀에 도착했지만 포토 확인 전인 수 */
    val atPixel: Int = 0,
    /** 실패·원인 불명 수 */
    val problems: Int = 0,
    /** 다시 보내기 요청 중(픽셀 확인 대기) 수 */
    val resendPending: Int = 0,
    /** 드라이브에 올렸고 픽셀이 가져가길 기다리는 수(보낼 차례와 따로 센다) */
    val inDrive: Int = 0,
    /** 이 폰 대기 / 픽셀로 가는 중 / 포토 올라감 / 전체(건너뜀·시험 파일 제외). 단계 숫자 줄·전체 진행 막대용 */
    val stages: StageCounts = StageCounts(),
    /** 자동 보내기가 꺼져 있는가(설정) */
    val autoSendOff: Boolean = false,
) {
    companion object {
        private val open = setOf(
            SendState.WAITING.name, SendState.SENDING_LAN.name, SendState.UPLOADING_DRIVE.name, SendState.IN_DRIVE.name,
        )
        private val arrived = setOf(SendState.RECEIVED.name, SendState.PHOTOS_CONFIRMED.name, SendState.VANISHED_UNKNOWN.name)

        /**
         * 장부에서 숫자를 뽑는다. 시험·수동 등록 파일(sha 가 m 으로 시작)은 뺀다(기존 SendProgress 와 같은 기준).
         * 이번 묶음 = 아직 안 끝난 파일 중 가장 먼저 등록된 시각 이후에 등록된 것들(끝난 것은 도착 수로 센다).
         */
        fun from(entries: List<SendEntry>, paired: Boolean, pixelOnline: Boolean, scanPending: Int, autoSendOff: Boolean = false): SenderHomeInput {
            val mine = entries.filter { !it.sha.startsWith("m") }
            val opened = mine.filter { it.state in open }
            val cutoff = opened.minOfOrNull { it.createdAt }
            val done = if (cutoff == null) 0 else mine.count { it.state in arrived && it.createdAt >= cutoff }
            return SenderHomeInput(
                paired = paired,
                pixelOnline = pixelOnline,
                sending = opened.count { it.state == SendState.SENDING_LAN.name || it.state == SendState.UPLOADING_DRIVE.name },
                sendingViaDrive = opened.any { it.state == SendState.UPLOADING_DRIVE.name } && opened.none { it.state == SendState.SENDING_LAN.name },
                waiting = opened.count { it.state == SendState.WAITING.name },
                inDrive = opened.count { it.state == SendState.IN_DRIVE.name },
                pixelSpaceWaiting = opened.count { it.state == SendState.WAITING.name && it.reason == Reason.PIXEL_SPACE },
                networkWaiting = opened.count { it.state == SendState.WAITING.name && it.reason == Reason.NETWORK },
                scanPending = scanPending,
                batchDone = done,
                batchTotal = opened.size + done,
                atPixel = mine.count { it.state == SendState.RECEIVED.name },
                problems = mine.count { it.state == SendState.FAILED.name || it.state == SendState.VANISHED_UNKNOWN.name },
                resendPending = mine.count { it.state == SendState.RESEND_PENDING.name },
                stages = StageCounts.of(mine.map { it.state }),
                autoSendOff = autoSendOff,
            )
        }
    }
}

object PixelOnline {
    /** 15분 주기 작업이 한두 번 실패해도 "연결 안 됨"으로 바로 바뀌지 않게 넉넉히 잡는다. */
    const val FRESH_MS = 40 * 60_000L

    fun isOnline(lastNewsAtMs: Long?, nowMs: Long): Boolean = lastNewsAtMs != null && lastNewsAtMs > 0 && nowMs - lastNewsAtMs <= FRESH_MS
}

object SenderHomeStatus {
    /**
     * 우선순위(위가 먼저): 짝짓기 안 됨 > 보내는 중 > 픽셀 연결 안 됨 > 픽셀 공간 부족 > 와이파이 기다림 >
     * 보낼 차례 > 드라이브에 올림(픽셀 가져가길 기다림) > 다시 보내기 기다림 > 확인 필요(실패·원인 불명) > 기존 사진 확인 중 > 포토 업로드 기다림 > 모두 올라감.
     * 모두 올라감은 대기·미확인·문제가 하나도 없을 때만.
     */
    fun decide(i: SenderHomeInput): Pair<SenderStatusKind, HomeCard> {
        val k: SenderStatusKind
        val card: HomeCard
        when {
            !i.paired -> { k = SenderStatusKind.NOT_PAIRED; card = HomeCard("NOT_PAIRED", "픽셀과 연결하세요", "픽셀의 QR 코드를 찍으면 끝납니다.", Tone.AMBER) }
            i.sending > 0 -> {
                k = SenderStatusKind.SENDING
                val total = maxOf(i.batchTotal, i.batchDone + i.sending)
                card = HomeCard("SENDING", "보내는 중 ${fmtCount(i.batchDone)} / ${fmtCount(total)}",
                    if (i.sendingViaDrive) "구글 드라이브로 보내는 중" else "집 와이파이로 보내는 중", Tone.BLUE,
                    if (total > 0) i.batchDone.toFloat() / total else 0f)
            }
            i.autoSendOff && i.waiting > 0 -> {
                // 엔진이 자동으로 보내지 않는다: 아래 "곧 자동으로 보냅니다"류 안내가 거짓이 되지 않게 먼저 처리
                k = SenderStatusKind.QUEUED
                card = HomeCard("QUEUED_MANUAL", "${fmtCount(i.waiting)}장 대기 · 자동 보내기 꺼짐", "(지금 보내기로 보냄)", Tone.GRAY)
            }
            !i.pixelOnline -> {
                k = SenderStatusKind.PIXEL_OFFLINE
                card = HomeCard("PIXEL_OFFLINE", "픽셀 연결 안 됨", "픽셀이 켜져 있고 같은 와이파이인지 확인하세요.", Tone.AMBER)
            }
            i.pixelSpaceWaiting > 0 -> {
                k = SenderStatusKind.PIXEL_FULL
                card = HomeCard("PIXEL_FULL", "픽셀 공간이 부족해 기다리는 중", "${fmtCount(i.pixelSpaceWaiting)}장 대기 · 포토가 공간을 비우면 이어 보냅니다.", Tone.AMBER)
            }
            i.networkWaiting > 0 -> {
                k = SenderStatusKind.WAIT_WIFI
                card = HomeCard("WAIT_WIFI", "와이파이 기다리는 중", "${fmtCount(i.networkWaiting)}장 대기 · 와이파이에 연결되면 보냅니다.", Tone.GRAY)
            }
            i.waiting > 0 -> {
                k = SenderStatusKind.QUEUED
                card = HomeCard("QUEUED", "${fmtCount(i.waiting)}장 보낼 차례", "곧 자동으로 보냅니다.", Tone.BLUE)
            }
            i.inDrive > 0 -> {
                k = SenderStatusKind.IN_DRIVE_WAIT
                card = HomeCard("IN_DRIVE_WAIT", "드라이브에 올림 · 픽셀이 가져가길 기다리는 중", "${fmtCount(i.inDrive)}장 · 픽셀이 드라이브에서 받으면 '픽셀 도착'으로 바뀝니다.", Tone.BLUE)
            }
            i.resendPending > 0 -> {
                k = SenderStatusKind.RESEND_WAIT
                card = HomeCard("RESEND_WAIT", "다시 보내기 기다리는 중", "${fmtCount(i.resendPending)}장 · 픽셀이 확인하면 이어 보냅니다.", Tone.GRAY)
            }
            i.problems > 0 -> {
                k = SenderStatusKind.NEEDS_CHECK
                card = HomeCard("NEEDS_CHECK", "확인 필요 ${fmtCount(i.problems)}장", "사진 탭의 '문제'에서 확인하세요.", Tone.RED)
            }
            i.scanPending > 0 -> {
                k = SenderStatusKind.SCANNING
                card = HomeCard("SCANNING", "기존 사진 확인 중", "${fmtCount(i.scanPending)}개 남음 · 이어서 계속 확인합니다.", Tone.BLUE)
            }
            i.atPixel > 0 -> {
                k = SenderStatusKind.AT_PIXEL
                card = HomeCard("AT_PIXEL", "픽셀에 도착 ${fmtCount(i.atPixel)}장 · 포토 확인 전", "업로드 여부는 픽셀 공간 확보 때 확인됩니다.", Tone.TEAL)
            }
            else -> {
                k = SenderStatusKind.ALL_DONE
                card = HomeCard("ALL_DONE", "모두 올라감 ✓", "보낼 사진이 없습니다.", Tone.GREEN)
            }
        }
        return k to card
    }
}

// ---------------- 보내는 폰: 단계별 숫자 줄 · 전체 진행 막대 · 마지막 시각 ----------------

/**
 * 단계별 개수(건너뜀·시험 파일 제외는 호출하는 쪽이 한다). 이 폰 대기 = 아직 안 보냄(다시 보내기 요청 포함),
 * 픽셀로 가는 중 = LAN·드라이브 전송 중 + 드라이브에 올림, 픽셀 도착, 포토 올라감, 문제 = 실패·원인 불명.
 */
data class StageCounts(val waiting: Int = 0, val toPixel: Int = 0, val atPixel: Int = 0, val uploaded: Int = 0, val problems: Int = 0) {
    val total: Int get() = waiting + toPixel + atPixel + uploaded + problems

    /** 전체 진행(올라감/전체). 전체가 0 이면 null. */
    val progress: Float? get() = if (total <= 0) null else uploaded.toFloat() / total

    /** "이 폰 대기 N · 픽셀로 가는 중 N · …" (0 인 항목은 생략, 모두 0 이면 빈 문자열) */
    fun line(): String = listOf(
        "이 폰 대기" to waiting, "픽셀로 가는 중" to toPixel, "픽셀 도착" to atPixel, "포토 올라감" to uploaded, "문제" to problems,
    ).filter { it.second > 0 }.joinToString(" · ") { "${it.first} ${fmtCount(it.second)}" }

    fun progressText(): String? = progress?.let { "전체 ${fmtCount(uploaded)} / ${fmtCount(total)} 올라감 (${(it * 100).toInt()}%)" }

    companion object {
        fun of(states: List<String>): StageCounts = StageCounts(
            waiting = states.count { it == SendState.WAITING.name || it == SendState.RESEND_PENDING.name },
            toPixel = states.count { it == SendState.SENDING_LAN.name || it == SendState.UPLOADING_DRIVE.name || it == SendState.IN_DRIVE.name },
            atPixel = states.count { it == SendState.RECEIVED.name },
            uploaded = states.count { it == SendState.PHOTOS_CONFIRMED.name },
            problems = states.count { it == SendState.FAILED.name || it == SendState.VANISHED_UNKNOWN.name },
        )
    }
}

object HomeAgo {
    /** "마지막 보냄 N분 전 · 픽셀 소식 N분 전". 값이 없으면 "없음". [fmtAgo] 는 (시각, 지금) -> "N분 전". */
    fun line(lastSentAt: Long, lastNewsAt: Long, now: Long, fmtAgo: (Long, Long) -> String): String =
        "마지막 보냄 ${fmtAgo(lastSentAt, now)} · 픽셀 소식 ${fmtAgo(lastNewsAt, now)}"
}

/** 사진 탭 "모두 확정" 결과 문구(§21). 명령을 보낸 적이 없거나 하루가 지났으면 null. */
object ConfirmAllText {
    const val DAY_MS = 24 * 3_600_000L

    /** @param unknownLeft 이 폰 장부에 아직 남은 원인 불명 수 */
    fun line(id: String?, sentAt: Long, hasResult: Boolean, ok: Boolean, msg: String, unknownLeft: Int, now: Long): String? {
        if (id == null) return null
        if (sentAt > 0 && now - sentAt > DAY_MS) return null
        if (!hasResult) return "픽셀 처리 기다리는 중(드라이브 경유는 몇 분 걸림)"
        if (ok) {
            val n = Regex("([0-9]+)\\s*개").find(msg)?.groupValues?.get(1)?.toIntOrNull()
            val head = if (n != null) "픽셀이 ${fmtCount(n)}개 확정" else "픽셀이 확정함"
            return if (unknownLeft > 0) "$head · 반영 중" else "$head · 반영됨"
        }
        if (msg == "대상 없음") {
            return if (unknownLeft > 0) "픽셀에 원인 불명 항목 없음 — 장부를 다시 맞추는 중" else "픽셀에 원인 불명 항목 없음"
        }
        return "픽셀이 처리하지 못했습니다: $msg"
    }
}

// ---------------- 보내는 폰: 3단계 줄 ----------------

data class PipelineStep(val stage: PhotoStage, val title: String, val detail: String, val count: Int, val tone: Tone)

object Pipeline {
    /** 단계별 개수: 이 폰 = 아직 픽셀에 안 간 것, 픽셀 = 도착했지만 포토 확인 전, 구글 포토 = 포토 확인됨. */
    fun counts(states: List<String>): Map<PhotoStage, Int> =
        listOf(PhotoStage.PHONE, PhotoStage.PIXEL, PhotoStage.PHOTOS).associateWith { st -> states.count { Stages.of(it) == st } }

    fun steps(states: List<String>, pixelOnline: Boolean, pixelFreeText: String?): List<PipelineStep> {
        val c = counts(states)
        val pixelDetail = if (!pixelOnline) "연결 안 됨" else "연결됨" + (pixelFreeText?.let { " · 남은 공간 $it" } ?: "")
        return listOf(
            PipelineStep(PhotoStage.PHONE, "이 폰", "보낼 사진", c.getValue(PhotoStage.PHONE), Tone.BLUE),
            PipelineStep(PhotoStage.PIXEL, "픽셀", pixelDetail, c.getValue(PhotoStage.PIXEL), if (pixelOnline) Tone.TEAL else Tone.GRAY),
            PipelineStep(PhotoStage.PHOTOS, "구글 포토", "원본으로 올라감", c.getValue(PhotoStage.PHOTOS), Tone.GREEN),
        )
    }
}

// ---------------- 받는 픽셀: 홈 상태 카드 ----------------

enum class ReceiverStatusKind { LOW_SPACE, RECEIVING, UPLOADING, ALL_CLEAN }

data class ReceiverHomeInput(
    /** 지금 받는 중인 파일 수 */
    val receiving: Int,
    /** 받았고 포토가 올리길 기다리는 수 */
    val waitingForPhotos: Int,
    val freeBytes: Long,
    /** 마지막으로 파일을 받은 시각(ms, 0 = 없음) */
    val lastReceivedAtMs: Long,
)

object ReceiverHomeStatus {
    /** 우선순위: 공간 부족 > 받는 중 > 포토에 올리는 중 > 모두 정리됨. */
    fun decide(i: ReceiverHomeInput, nowMs: Long, fmtBytes: (Long) -> String, fmtAgo: (Long, Long) -> String): Pair<ReceiverStatusKind, HomeCard> = when {
        i.freeBytes < StatusBuilder.LOW_SPACE ->
            ReceiverStatusKind.LOW_SPACE to HomeCard("LOW_SPACE", "공간 부족", "남은 공간 ${fmtBytes(i.freeBytes)} · 포토 공간 확보가 필요합니다.", Tone.RED)
        i.receiving > 0 ->
            ReceiverStatusKind.RECEIVING to HomeCard("RECEIVING", "사진 받는 중 ${fmtCount(i.receiving)}장", "받은 뒤 포토가 올립니다.", Tone.BLUE)
        i.waitingForPhotos > 0 ->
            ReceiverStatusKind.UPLOADING to HomeCard("UPLOADING", "포토에 올리는 중 ${fmtCount(i.waitingForPhotos)}장",
                "올라갈 사진 ${fmtCount(i.waitingForPhotos)}장" + (if (i.lastReceivedAtMs > 0) " · 마지막으로 받은 것 ${fmtAgo(i.lastReceivedAtMs, nowMs)}" else ""), Tone.TEAL)
        else ->
            ReceiverStatusKind.ALL_CLEAN to HomeCard("ALL_CLEAN", "모두 정리됨 ✓", "올릴 사진이 없습니다.", Tone.GREEN)
    }
}

/** 남은 공간 막대(순수). */
object SpaceBar {
    fun fraction(free: Long, total: Long): Float = if (total <= 0) 0f else (free.toDouble() / total).coerceIn(0.0, 1.0).toFloat()

    /** 자동 비움 기준(6GB) 아래면 주의 색. */
    fun tone(free: Long): Tone = if (free < AutoCleanPolicy.LOW_FREE_BYTES) Tone.AMBER else Tone.TEAL

    fun hint(): String = "${AutoCleanPolicy.LOW_FREE_BYTES / GB}GB 아래로 내려가면 올라간 사진을 자동으로 비웁니다"
}

// ---------------- 받는 픽셀: 준비 상태 체크리스트(기존 마법사 단계 재사용) ----------------

data class ReadyItem(val step: WizardStep, val done: Boolean)

object Readiness {
    fun items(role: String, progress: WizardProgress): List<ReadyItem> {
        val steps = WizardSteps.forRole(role)
        return steps.map { ReadyItem(it, progress.isDone(it)) }
    }

    fun undone(items: List<ReadyItem>): Int = items.count { !it.done }
}

// ---------------- 연결 QR ----------------

data class PairQrData(val host: String, val port: Int, val code: String, val name: String)

sealed class PairQrResult {
    data class Ok(val data: PairQrData) : PairQrResult()
    data class Invalid(val reason: String) : PairQrResult()
}

/**
 * 연결 QR 의 내용: `pixelrelay://pair?h=<IPv4>&p=<포트>&c=<6자리>&n=<이름>`.
 * QR 은 화면의 6자리 숫자(1회용·5분)를 그대로 담을 뿐이다. 새 우회 경로가 아니다.
 * 읽을 때는 사설 IPv4 주소만 받는다(바깥 주소로 사진을 보내게 만드는 QR 을 막기 위해).
 */
object PairQr {
    const val SCHEME = "pixelrelay"
    const val HOST = "pair"
    private const val MAX_TEXT = 600
    private const val MAX_NAME = 40
    const val DEFAULT_NAME = "픽셀"

    fun build(host: String, port: Int, code: String, name: String): String {
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        return "$SCHEME://$HOST?h=${enc(host)}&p=$port&c=${enc(code)}&n=${enc(name.take(MAX_NAME))}"
    }

    /** "482931" -> "482 931" */
    fun spaced(code: String): String = if (code.length == 6) code.substring(0, 3) + " " + code.substring(3) else code

    /** 사설(RFC1918)·링크로컬 IPv4 문자열인가. */
    fun isPrivateIpv4(h: String): Boolean {
        val parts = h.split('.')
        if (parts.size != 4) return false
        val n = parts.map { p ->
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return false
            p.toInt().also { if (it > 255) return false }
        }
        return n[0] == 10 || (n[0] == 172 && n[1] in 16..31) || (n[0] == 192 && n[1] == 168) || (n[0] == 169 && n[1] == 254)
    }

    /** expectedPort 를 주면 그 포트만 받는다(앱이 쓰는 포트와 다르면 짝지어도 쓸 수 없으므로). */
    fun parse(text: String, expectedPort: Int? = null): PairQrResult {
        val t = text.trim()
        if (t.isEmpty() || t.length > MAX_TEXT) return PairQrResult.Invalid("픽셀중계 QR 코드가 아닙니다.")
        val prefix = "$SCHEME://$HOST?"
        if (!t.startsWith(prefix, ignoreCase = false)) return PairQrResult.Invalid("픽셀중계 QR 코드가 아닙니다.")
        val q = t.substring(prefix.length)
        val map = HashMap<String, String>()
        for (pair in q.split('&')) {
            if (pair.isEmpty()) continue
            val i = pair.indexOf('=')
            if (i <= 0) return PairQrResult.Invalid("QR 코드 내용이 올바르지 않습니다.")
            val k = pair.substring(0, i)
            val v = try { java.net.URLDecoder.decode(pair.substring(i + 1), "UTF-8") } catch (e: IllegalArgumentException) {
                return PairQrResult.Invalid("QR 코드 내용이 올바르지 않습니다.")
            }
            if (map.put(k, v) != null) return PairQrResult.Invalid("QR 코드 내용이 올바르지 않습니다.")
        }
        val h = map["h"]; val p = map["p"]; val c = map["c"]
        if (h.isNullOrEmpty() || p.isNullOrEmpty() || c.isNullOrEmpty()) return PairQrResult.Invalid("QR 코드에 필요한 내용이 빠져 있습니다.")
        if (!isPrivateIpv4(h)) return PairQrResult.Invalid("집 와이파이 주소가 아닌 QR 코드입니다.")
        val port = p.takeIf { it.length <= 5 && it.all { ch -> ch in '0'..'9' } }?.toInt()
        if (port == null || port !in 1..65535) return PairQrResult.Invalid("QR 코드의 포트가 올바르지 않습니다.")
        if (expectedPort != null && port != expectedPort) return PairQrResult.Invalid("이 앱이 쓰는 포트와 다른 QR 코드입니다.")
        if (c.length != 6 || !c.all { it in '0'..'9' }) return PairQrResult.Invalid("QR 코드의 6자리 숫자가 올바르지 않습니다.")
        val name = (map["n"] ?: "").trim().take(MAX_NAME).ifEmpty { DEFAULT_NAME }
        return PairQrResult.Ok(PairQrData(h, port, c, name))
    }
}

/** 받는 픽셀이 기억하는 짝지은 폰(이름·연결한 시각). */
data class PairedDevice(val name: String, val pairedAtMs: Long) {
    companion object {
        /** DataStore 문자열 집합 한 칸 <-> 값. 이름에 구분자·줄바꿈이 들어가지 않게 정리한다. */
        fun encode(name: String, atMs: Long): String = "$atMs|" + name.replace('|', ' ').replace('\n', ' ').replace('\r', ' ').trim().take(40)

        fun decode(s: String): PairedDevice? {
            val i = s.indexOf('|')
            if (i <= 0) return null
            val at = s.substring(0, i).toLongOrNull() ?: return null
            return PairedDevice(s.substring(i + 1).ifEmpty { "기기" }, at)
        }
    }
}

// ---------------- 보내는 폰: 사진 탭 여러 장 고르기 ----------------

/**
 * 고른 사진들에 쓸 수 있는 동작(순수 함수).
 * - 보내지 않기 / 선택한 사진 보내기: 아직 안 보낸 것(WAITING)만 대상.
 * - 픽셀에서 지우기: 픽셀에 도착해 포토 확인 전(RECEIVED)인 것만 대상.
 * - 전송 중(SENDING_LAN·UPLOADING_DRIVE·IN_DRIVE)·포토 확인됨·문제 항목은 어느 동작의 대상도 아니다(선택은 되지만 제외된다).
 */
data class SelectionPlan(val waiting: List<String>, val received: List<String>, val ignored: Int) {
    val canExclude: Boolean get() = waiting.isNotEmpty()
    val canSendSelected: Boolean get() = waiting.isNotEmpty()
    val canDeleteFromPixel: Boolean get() = received.isNotEmpty()
}

object PhotoSelection {
    fun plan(selected: List<SendEntry>): SelectionPlan {
        val w = selected.filter { it.state == SendState.WAITING.name }.map { it.sha }
        val r = selected.filter { it.state == SendState.RECEIVED.name }.map { it.sha }
        return SelectionPlan(w, r, selected.size - w.size - r.size)
    }

    fun deleteConfirmText(n: Int): String =
        "픽셀에서 ${fmtCount(n)}장을 지웁니다. 이미 구글 포토에 올라갔다면 포토에서는 지워지지 않으니 포토에서 직접 지우세요."
}
