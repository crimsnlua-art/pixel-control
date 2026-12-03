package com.pixelrelay.ui

import android.Manifest
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pixelrelay.Graph
import com.pixelrelay.core.BackfillDates
import com.pixelrelay.core.BackfillMode
import com.pixelrelay.core.CleanupText
import com.pixelrelay.core.DriveKnown
import com.pixelrelay.core.DriveUse
import com.pixelrelay.core.FolderRow
import com.pixelrelay.core.FolderSelection
import com.pixelrelay.core.GB
import com.pixelrelay.core.HomeCard
import com.pixelrelay.core.HomeText
import com.pixelrelay.core.PhotoStage
import com.pixelrelay.core.Pipeline
import com.pixelrelay.core.PipelineStep
import com.pixelrelay.core.PixelOnline
import com.pixelrelay.core.QueueMode
import com.pixelrelay.core.ReceiverConfig
import com.pixelrelay.core.RemoteCommand
import com.pixelrelay.core.SendState
import com.pixelrelay.core.SenderHomeInput
import com.pixelrelay.core.SenderHomeStatus
import com.pixelrelay.core.SenderSettings
import com.pixelrelay.core.Tone
import com.pixelrelay.core.WarnCode
import com.pixelrelay.sender.FailureText
import com.pixelrelay.sender.SenderScheduler
import kotlinx.coroutines.launch

internal fun stateLabel(s: String): String = when (s) {
    "WAITING" -> "대기"
    "SENDING_LAN" -> "LAN 전송 중"
    "UPLOADING_DRIVE" -> "드라이브 올리는 중"
    "IN_DRIVE" -> "드라이브 대기열"
    "RECEIVED" -> "픽셀 도착"
    "PHOTOS_CONFIRMED" -> "포토 확인됨"
    "VANISHED_UNKNOWN" -> "원인 불명(사라짐)"
    "RESEND_PENDING" -> "다시 보내기 요청 중(픽셀 확인 대기)"
    "FAILED" -> "실패"
    "SKIPPED" -> "건너뜀"
    else -> s
}

@Composable
fun SenderApp() {
    var tab by remember { mutableStateOf(0) }
    var overlay by remember { mutableStateOf<String?>(null) }
    val seen by poll(1000) { Graph.settings.wizardSeen(SettingsStore.ROLE_SENDER) }
    var autoShown by remember { mutableStateOf(false) }
    // 첫 실행: 아직 마법사를 본 적이 없으면 자동으로 연다
    LaunchedEffect(seen) { if (seen == false && !autoShown) { autoShown = true; overlay = "wizard" } }
    if (overlay != null) {
        Scaffold { pad ->
            Column(Modifier.padding(pad).padding(horizontal = 16.dp).fillMaxSize()) {
                when (overlay) {
                    "wizard" -> SetupWizard(SettingsStore.ROLE_SENDER) { overlay = null }
                    "connect" -> SenderConnectScreen { overlay = null }
                    else -> FreeTrialScreen { overlay = null }
                }
            }
        }
        return
    }
    val titles = listOf("홈", "사진", "설정")
    val tabIcons = listOf(com.pixelrelay.R.drawable.ic_home, com.pixelrelay.R.drawable.ic_photos, com.pixelrelay.R.drawable.ic_settings)
    Scaffold(bottomBar = {
        NavigationBar(containerColor = androidx.compose.ui.graphics.Color.White) {
            titles.forEachIndexed { i, t ->
                NavigationBarItem(selected = tab == i, onClick = { tab = i }, icon = { androidx.compose.material3.Icon(androidx.compose.ui.res.painterResource(tabIcons[i]), contentDescription = t) }, label = { Text(t) })
            }
        }
    }) { pad ->
        Column(Modifier.padding(pad).padding(horizontal = 16.dp).fillMaxSize()) {
            when (tab) {
                0 -> SenderHome(onOpenConnect = { overlay = "connect" })
                1 -> SenderPhotos()
                else -> SenderSettingsScreen(onOpenWizard = { overlay = "wizard" }, onOpenTrial = { overlay = "trial" }, onOpenConnect = { overlay = "connect" })
            }
        }
    }
}

/** 보내는 폰 홈이 그리는 값(화면은 이것만 본다 — 미리보기도 이 값으로 그린다). */
data class SenderHomeUi(
    val kind: String,
    val card: HomeCard,
    val steps: List<PipelineStep>,
    val warns: List<String>,
    val grayNote: String?,
    val hint: String?,
    val freeUpLine: String?,
    val showConnect: Boolean,
    /** 단계별 숫자 줄("이 폰 대기 N · …", 모두 0 이면 빈 문자열) · 전체 진행 막대 · 마지막 보냄/픽셀 소식 */
    val stageLine: String = "",
    val progress: Float? = null,
    val progressText: String? = null,
    val agoLine: String? = null,
)

private fun stageIcon(s: PhotoStage): Int = when (s) { PhotoStage.PHONE -> com.pixelrelay.R.drawable.ic_phone; PhotoStage.PIXEL -> com.pixelrelay.R.drawable.ic_pixel; else -> com.pixelrelay.R.drawable.ic_cloud }

@Composable
private fun SenderHome(onOpenConnect: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val entries by poll(2000) { Graph.db.send().all() }
    val paired by poll(3000) { Graph.settings.pairing() != null }
    val lan by poll(3000) { Graph.remoteStatus.load("lan") }
    val drv by poll(3000) { Graph.remoteStatus.load("drive") }
    val driveAuth by poll(3000) { (Graph.meta.getLong("driveAuthProblem") ?: 0L) == 1L }
    val driveUsed by poll(3000) { Graph.driveUsed() }
    val scanPending by poll(3000) { (Graph.meta.getLong(com.pixelrelay.sender.SenderEngine.KEY_SCAN_PENDING) ?: 0L).toInt() }
    val sset by poll(3000) { Graph.settings.sender() }
    val lastSent by poll(3000) { Graph.meta.getLong(com.pixelrelay.sender.SenderEngine.KEY_LAST_SENT_AT) ?: 0L }
    var msg by remember { mutableStateOf("") }
    var confirmVideo by remember { mutableStateOf(false) }
    var showWarns by remember { mutableStateOf(false) }

    fun doSend() {
        // 이번 배치(아직 픽셀에 도착하지 않은 파일)의 sha 를 알려, 업로드가 끝나기 전에 픽셀이 소진되지 않게 한다
        val batchShas = entries.orEmpty()
            .filter { it.state in setOf("WAITING", "SENDING_LAN", "UPLOADING_DRIVE", "IN_DRIVE") && !it.sha.startsWith("m") }
            .map { it.sha }
        SenderScheduler.runNow(ctx, true)
        scope.launch {
            msg = try { HomeText.sendNow(Graph.senderCommands.send(RemoteCommand(RemoteCommand.SEND_NOW, expectShas = batchShas))) }
            catch (e: Exception) { "픽셀에 명령을 보내지 못했습니다: ${FailureText.korean(e, LocalNetworkPermission.granted(ctx))}" }
        }
    }

    val list = entries
    val isPaired = paired
    if (list == null || isPaired == null) {
        Text("불러오는 중...", Modifier.padding(24.dp))
        return
    }
    val latest = listOfNotNull(lan, drv).maxByOrNull { it.at }
    val online = PixelOnline.isOnline(latest?.at, System.currentTimeMillis())
    val homeInput = SenderHomeInput.from(list, isPaired, online, scanPending ?: 0, autoSendOff = sset?.autoSend == false)
    val (kind, card) = SenderHomeStatus.decide(homeInput)

    // 경고는 있을 때만(한 줄 배너, 누르면 전부)
    val warns = ArrayList<String>()
    if (!Graph.mediaSource.hasFullMediaAccess()) warns += "사진·영상 접근이 전체 허용이 아닙니다. 자동 감지가 멈춰 있습니다."
    if (!Graph.mediaSource.hasLocationAccess()) warns += "위치 정보(미디어 위치) 권한이 없어 파일 전송이 '권한필요'로 대기합니다."
    // 연결 안 함을 고른 폰(또는 아직 읽는 중)에서는 드라이브 경고를 띄우지 않는다
    DriveUse.homeAuthWarning(DriveKnown.used(driveUsed), driveAuth == true)?.let { warns += it }
    HomeText.accessibilityWarning(latest?.status)?.let { warns += it }
    latest?.status?.let { st -> DriveUse.visibleWarnings(st.warnings, DriveKnown.used(driveUsed)) }?.forEach { warns += "픽셀: " + WarnCode.korean(it.code) }
    val progress = com.pixelrelay.core.SendProgress.of(list, scanPending ?: 0, driveUsed != false)
    if (!progress.driveUsed && progress.inDrive > 0) warns += "드라이브에 남은 ${progress.inDrive}개(드라이브 연결 필요)"

    val hint = if (sset != null) HomeText.emptyHint(progress.remaining, progress.scanPending, sset!!.backfillMode) else null
    val freeUpLine = latest?.status?.let { st ->
        CleanupText.resultLine(st.cleanupResult, fmtAgo(HomeText.resultAtOnLocalClock(st, latest.at)))
    }
    val ui = SenderHomeUi(
        kind = card.kind, card = card,
        steps = Pipeline.steps(list.map { it.state }, online, latest?.status?.let { fmtBytes(it.freeBytes) }),
        warns = warns,
        grayNote = DriveUse.skippedNote(driveUsed != false),
        hint = hint,
        freeUpLine = freeUpLine,
        showConnect = !isPaired || !online,
        stageLine = homeInput.stages.line(),
        progress = homeInput.stages.progress,
        progressText = homeInput.stages.progressText(),
        agoLine = com.pixelrelay.core.HomeAgo.line(lastSent ?: 0L, latest?.at ?: 0L, System.currentTimeMillis()) { t, n -> fmtAgo(t, n) },
    )
    SenderHomeContent(
        ui = ui, msg = msg,
        onSend = {
            val net = Graph.net.snapshot()
            val videoWaiting = list.any { it.isVideo && it.state == SendState.WAITING.name }
            if (videoWaiting && net.metered) confirmVideo = true else doSend()
        },
        onWarns = { showWarns = true },
        onConnect = onOpenConnect,
        onFreeUp = {
            scope.launch {
                msg = try { HomeText.freeUp(Graph.senderCommands.send(RemoteCommand(RemoteCommand.FREE_UP_SPACE))) }
                catch (e: Exception) { "픽셀에 명령을 보내지 못했습니다: ${FailureText.korean(e, LocalNetworkPermission.granted(ctx))}" }
            }
        },
    )

    if (showWarns) {
        AlertDialog(
            onDismissRequest = { showWarns = false },
            title = { Text("확인할 것") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { warns.forEach { Text("• $it") } } },
            confirmButton = { TextButton(onClick = { showWarns = false }) { Text("닫기") } },
        )
    }
    if (confirmVideo) {
        AlertDialog(
            onDismissRequest = { confirmVideo = false },
            title = { Text("모바일 데이터로 영상 보내기") },
            text = { Text("대기 중인 영상이 있고 지금은 모바일 데이터입니다. 데이터 조건을 무시하고 보낼까요?") },
            confirmButton = { TextButton(onClick = { confirmVideo = false; doSend() }) { Text("보내기") } },
            dismissButton = { TextButton(onClick = { confirmVideo = false }) { Text("취소") } },
        )
    }
}

@Composable
fun SenderHomeContent(
    ui: SenderHomeUi, msg: String,
    onSend: () -> Unit, onWarns: () -> Unit, onConnect: () -> Unit, onFreeUp: () -> Unit,
) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("픽셀중계", fontSize = 26.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
        if (ui.warns.isNotEmpty()) WarnBanner(ui.warns.first(), ui.warns.size - 1, onWarns)
        BigStatusCard(ui.card, glyphFor(ui.kind))
        // 앱은 포토 업로드를 직접 모른다: 픽셀 공간 확보 때 확인되므로 바로 확인해 볼 수 있게 한다
        if (ui.kind == "AT_PIXEL") TextButton(onClick = onFreeUp) { Text("지금 확인", color = Pr.Blue) }
        if (ui.showConnect) TextButton(onClick = onConnect) { Text("픽셀 연결하기 ›", color = Pr.Blue) }
        if (ui.stageLine.isNotEmpty() || ui.progress != null || ui.agoLine != null) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ui.progress?.let { p ->
                    androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth().height(8.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(4.dp)).background(androidx.compose.ui.graphics.Color(0xFFE4E2DA))) {
                        androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth(p.coerceIn(0f, 1f)).height(8.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(4.dp)).background(Pr.Blue))
                    }
                }
                ui.progressText?.let { Text(it, fontSize = 12.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold) }
                if (ui.stageLine.isNotEmpty()) Text(ui.stageLine, fontSize = 12.sp, color = androidx.compose.ui.graphics.Color(0xFF5F5E5A))
                ui.agoLine?.let { Text(it, fontSize = 12.sp, color = androidx.compose.ui.graphics.Color(0xFF5F5E5A)) }
            }
        }
        WhiteCard {
            ui.steps.forEachIndexed { i, s -> StepLine(s.title, s.detail, s.count, s.tone, stageIcon(s.stage), i == ui.steps.lastIndex) }
        }
        BigButton("지금 보내기", onClick = onSend)
        Text(ui.hint ?: "새로 찍은 사진은 와이파이에서 자동으로 보냅니다.", fontSize = 12.sp, color = androidx.compose.ui.graphics.Color(0xFF5F5E5A),
            modifier = Modifier.fillMaxWidth(), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        ui.grayNote?.let { Text(it, fontSize = 12.sp, color = androidx.compose.ui.graphics.Color(0xFF5F5E5A)) }
        if (msg.isNotEmpty()) Text(msg, fontSize = 13.sp)
        ui.freeUpLine?.let { line ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(line, Modifier.weight(1f), fontSize = 12.sp, color = androidx.compose.ui.graphics.Color(0xFF5F5E5A))
                TextButton(onClick = onFreeUp) { Text("픽셀 공간 확보") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SenderSettingsScreen(onOpenWizard: () -> Unit, onOpenTrial: () -> Unit, onOpenConnect: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val cur by poll(5000) { Graph.settings.sender() }
    val pairing by poll(3000) { Graph.settings.pairing() }
    val entries by poll(5000) { Graph.db.send().all() }
    val lan by poll(5000) { Graph.remoteStatus.load("lan") }
    val drv by poll(5000) { Graph.remoteStatus.load("drive") }
    var loaded by remember { mutableStateOf(false) }
    var photoMobile by remember { mutableStateOf(true) }
    var videoMobile by remember { mutableStateOf(false) }
    var autoSend by remember { mutableStateOf(true) }
    var dailyMb by remember { mutableStateOf("2048") }
    var mode by remember { mutableStateOf(QueueMode.IMMEDIATE) }
    var thrGb by remember { mutableStateOf("10") }
    var resGb by remember { mutableStateOf("3") }
    var msg by remember { mutableStateOf("") }
    var advanced by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }

    // 폴더 체크 목록: 사진·영상이 있는 폴더를 MediaStore 에서 모아 파일 수와 함께 보여 준다
    var folderRows by remember { mutableStateOf<List<FolderRow>>(emptyList()) }
    var folderListed by remember { mutableStateOf(false) }
    var checked by remember { mutableStateOf<Set<String>>(emptySet()) }
    // 기존 사진도 보내기
    var backfill by remember { mutableStateOf(BackfillMode.NONE) }
    var sinceSec by remember { mutableStateOf(0L) }
    var dateDialog by remember { mutableStateOf<com.pixelrelay.core.DateDialogState?>(null) }

    LaunchedEffect(cur) {
        val c = cur
        if (c != null && !loaded) {
            loaded = true
            photoMobile = c.photoOverMobile; videoMobile = c.videoOverMobile; autoSend = c.autoSend; dailyMb = (c.dailyLimitBytes / (1024 * 1024)).toString()
            backfill = c.backfillMode
            // 기본 날짜(30일 전)도 기기 시간대의 그 날 자정으로 맞춘다(날짜 선택기·저장값과 같은 기준)
            sinceSec = if (c.backfillMode == BackfillMode.SINCE) c.sendFromSec ?: 0L
            else BackfillDates.startOfDaySec(BackfillDates.toPickerMs(System.currentTimeMillis() / 1000 - 30L * 86400))
            val counts = try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Graph.mediaSource.folderCounts() }
            } catch (e: Exception) { emptyMap() }
            folderListed = counts.isNotEmpty()
            val rows = FolderSelection.rows(counts, c.watchFolders, c.excludeFolders)
            folderRows = rows
            checked = rows.filter { it.checked }.map { it.path }.toSet()
        }
    }

    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("설정", fontSize = 26.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))

        // ---- 자주 쓰는 것 ----
        WhiteCard("보낼 폴더") {
            Text("체크한 폴더의 사진·영상을 보냅니다. 기본은 카메라 폴더(DCIM/Camera)입니다. 하위 폴더도 함께 보내며, 체크하지 않은 하위 폴더는 뺍니다.", fontSize = 13.sp)
            if (!loaded) Text("불러오는 중...")
            else if (folderRows.isEmpty()) Text("사진·영상이 있는 폴더를 찾지 못했습니다. 사진 읽기 권한을 확인하세요.")
            folderRows.forEach { r ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(checked = r.path in checked, onCheckedChange = { on -> checked = if (on) checked + r.path else checked - r.path })
                    Text("${r.path}  (${r.count}개)", Modifier.weight(1f))
                }
            }
        }
        WhiteCard("기존 사진 보내기") {
            Text("기본은 앱을 쓰기 시작한 뒤 새로 찍은 것만 보냅니다. 이미 있던 사진·영상도 보내려면 고르세요. 이미 보낸 파일은 다시 보내지 않고, 최근 것부터 보냅니다. 양이 많으면 오래 걸리고, 픽셀 공간이 모자라면 기다렸다가 이어 보냅니다.", fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(backfill == BackfillMode.NONE, { backfill = BackfillMode.NONE }, { Text("새 사진만") })
                FilterChip(backfill == BackfillMode.ALL, { backfill = BackfillMode.ALL }, { Text("전부") })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                FilterChip(backfill == BackfillMode.SINCE, { dateDialog = com.pixelrelay.core.DateDialogState.open(backfill); backfill = BackfillMode.SINCE }, { Text("이 날짜 이후") })
                if (backfill == BackfillMode.SINCE) OutlinedButton(onClick = { dateDialog = com.pixelrelay.core.DateDialogState.open(backfill) }) { Text(BackfillDates.label(sinceSec)) }
            }
            if (backfill == BackfillMode.ALL) {
                val n = folderRows.filter { it.path in checked }.sumOf { it.count }
                Text("지금 체크한 폴더에는 사진·영상이 ${n}개 있습니다.")
            }
        }
        WhiteCard("자동 보내기") {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("새 사진을 자동으로 보내기", Modifier.weight(1f)); Switch(autoSend, { autoSend = it })
            }
            Text("끄면 사진은 계속 확인해 '대기'로 모아 두고 자동으로 보내지 않습니다. 홈의 '지금 보내기'는 대기 중인 사진을 모두 보내고, 사진 탭에서 골라 보낼 수도 있습니다. 아래 '저장'을 눌러야 적용됩니다.", fontSize = 13.sp)
        }
        WhiteCard("연결된 픽셀") {
            Text(if (pairing != null) "연결됨: ${pairing?.host?.ifEmpty { "(주소 자동 탐색)" }}" else "아직 연결하지 않았습니다.")
            OutlinedButton(onClick = onOpenConnect) { Text(if (pairing != null) "다시 연결" else "픽셀 연결") }
        }
        Button(onClick = {
            scope.launch {
                val base = Graph.settings.sender()
                // 폴더 목록을 못 불러왔으면 기존 폴더 규칙을 그대로 둔다
                val (watch, exclude) =
                    if (folderListed) FolderSelection.toRules(folderRows.map { it.path }, checked, base.excludeFolders, base.watchFolders) else base.watchFolders to base.excludeFolders
                Graph.settings.saveSender(
                    base.copy(
                        watchFolders = watch, excludeFolders = exclude,
                        photoOverMobile = photoMobile, videoOverMobile = videoMobile, autoSend = autoSend,
                        dailyLimitBytes = (dailyMb.toLongOrNull() ?: 2048L) * 1024 * 1024,
                    ),
                )
                Graph.settings.setSendFrom(SenderSettings.sendFromFor(backfill, sinceSec))
                SenderScheduler.runNow(ctx, false)   // 새 기준으로 바로 한 번 훑는다
                msg = "저장했습니다"
            }
        }, modifier = Modifier.fillMaxWidth()) { Text("저장") }
        if (msg.isNotEmpty()) Text(msg)

        // ---- 고급(접기) ----
        TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "고급 ▲" else "고급 ▼") }
        if (advanced) {
            AccountSection(allowSkip = true)
            WhiteCard("데이터 한도") {
                Row { Text("사진도 모바일 데이터로 올리기", Modifier.weight(1f)); Switch(photoMobile, { photoMobile = it }) }
                Row { Text("영상도 모바일 데이터로 올리기", Modifier.weight(1f)); Switch(videoMobile, { videoMobile = it }) }
                OutlinedTextField(dailyMb, { dailyMb = it.filter(Char::isDigit) }, label = { Text("하루 데이터 한도(MB)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                Text("위 값은 맨 위의 '저장'을 눌러야 적용됩니다.", fontSize = 12.sp)
            }
            WhiteCard("픽셀 받기 방식(픽셀에 적용)") {
                Row { FilterChip(mode == QueueMode.IMMEDIATE, { mode = QueueMode.IMMEDIATE }, { Text("바로") }); Text("  "); FilterChip(mode == QueueMode.CAPACITY, { mode = QueueMode.CAPACITY }, { Text("용량") }) }
                OutlinedTextField(thrGb, { thrGb = it.filter(Char::isDigit) }, label = { Text("용량 문턱(GB)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(resGb, { resGb = it.filter(Char::isDigit) }, label = { Text("드라이브 여유(GB)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                Button(onClick = {
                    scope.launch {
                        val cfg = ReceiverConfig(mode, (thrGb.toLongOrNull() ?: 10L) * GB, (resGb.toLongOrNull() ?: 3L) * GB)
                        msg = try { "픽셀에 설정 전달(${Graph.senderCommands.send(RemoteCommand(RemoteCommand.SET_CONFIG, config = cfg))})" } catch (e: Exception) { "전달 실패: ${e.message}" }
                    }
                }) { Text("픽셀에 적용") }
            }
            WhiteCard("권한") {
                Text("사진·영상은 '전체 허용'이어야 합니다(부분 허용이면 자동 감지가 멈춥니다).", fontSize = 13.sp)
                PermissionRow("사진·영상 읽기", PermLists.media())
                PermissionRow("사진 위치 정보(원본 GPS)", listOf(Manifest.permission.ACCESS_MEDIA_LOCATION))
                if (PermLists.notifications().isNotEmpty()) PermissionRow("알림", PermLists.notifications())
                if (remember { LocalNetworkPermission.definedOnDevice(ctx) }) PermissionRow("로컬 네트워크(Android 16+)", listOf(LocalNetworkPermission.NAME))
            }
            WhiteCard("도우미") {
                Text("권한·배터리·구글 계정·연결을 단계별로 확인합니다.", fontSize = 13.sp)
                OutlinedButton(onClick = onOpenWizard) { Text("설정 마법사 열기") }
                OutlinedButton(onClick = onOpenTrial) { Text("무료 업로드 확인 시험") }
            }
            UpdateCard(isSender = true)
            TextButton(onClick = { details = !details }) { Text(if (details) "자세히 ▲" else "자세히 ▼") }
            if (details) {
                WhiteCard("상태별 개수") {
                    val c = entries.orEmpty().groupingBy { it.state }.eachCount()
                    SendState.values().forEach { s -> Text("${stateLabel(s.name)}: ${c[s.name] ?: 0}") }
                }
                WhiteCard("픽셀 상태") {
                    @Composable fun line(name: String, s: com.pixelrelay.sender.RemoteStatusStore.Saved?) {
                        if (s == null) { Text("$name: 소식 없음"); return }
                        val st = s.status
                        Text("$name: ${fmtAgo(s.at)} · 남은 ${fmtBytes(st.freeBytes)} · 배터리 ${st.batteryPct}%${if (st.charging) "(충전)" else ""} · ${st.tempC}℃")
                        Text("   포토 확인 ${st.counts.confirmed} · 대기 ${st.counts.published} · 원인불명 ${st.counts.vanished} · 실패 ${st.counts.failed}")
                    }
                    line("LAN", lan)
                    line("드라이브", drv)
                    val latest = listOfNotNull(lan, drv).maxByOrNull { it.at }
                    if (latest != null) Text("마지막 소식 경로: ${if (latest.via == "lan") "LAN" else "드라이브"}")
                }
            }
        }
    }

    dateDialog?.let { dlg ->
        val st = rememberDatePickerState(initialSelectedDateMillis = BackfillDates.toPickerMs(sinceSec))
        DatePickerDialog(
            onDismissRequest = { backfill = dlg.cancel(); dateDialog = null },
            confirmButton = {
                TextButton(onClick = {
                    val ms = st.selectedDateMillis
                    if (ms != null) { sinceSec = BackfillDates.startOfDaySec(ms); backfill = dlg.confirm() } else backfill = dlg.cancel()
                    dateDialog = null
                }) { Text("확인") }
            },
            dismissButton = { TextButton(onClick = { backfill = dlg.cancel(); dateDialog = null }) { Text("취소") } },
        ) { DatePicker(state = st) }
    }
}

// ---------------- 미리보기(에뮬레이터 없이 확인) ----------------

@Preview(showBackground = true, widthDp = 360, heightDp = 760, name = "보내는 폰 홈")
@Composable
private fun SenderHomePreview() {
    PixelTheme {
        val (_, card) = SenderHomeStatus.decide(SenderHomeInput(true, true, 8, false, 213, 0, 0, 0, 412, 625))
        val states = List(213) { "WAITING" } + List(39) { "RECEIVED" } + List(1291) { "PHOTOS_CONFIRMED" }
        Column(Modifier.padding(16.dp)) {
            SenderHomeContent(
                SenderHomeUi(card.kind, card, Pipeline.steps(states, true, "15.0GB"), listOf("자동 공간 확보 꺼짐(픽셀 접근성 권한 필요)"), null, null, "마지막 공간 확보 결과: 눌렀음 (3분 전)", false),
                "", {}, {}, {}, {},
            )
        }
    }
}
