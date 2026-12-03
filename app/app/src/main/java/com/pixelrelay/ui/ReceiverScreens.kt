package com.pixelrelay.ui

import android.os.Environment
import android.os.StatFs
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pixelrelay.Graph
import com.pixelrelay.core.CleanupText
import com.pixelrelay.core.GB
import com.pixelrelay.core.HomeCard
import com.pixelrelay.core.PairQr
import com.pixelrelay.core.PairedDevice
import com.pixelrelay.core.Proto
import com.pixelrelay.core.QueueMode
import com.pixelrelay.core.ReadyItem
import com.pixelrelay.core.Readiness
import com.pixelrelay.core.ReceiverConfig
import com.pixelrelay.core.ReceiverHomeInput
import com.pixelrelay.core.ReceiverHomeStatus
import com.pixelrelay.core.RecvState
import com.pixelrelay.core.RemoteCommand
import com.pixelrelay.core.SpaceBar
import com.pixelrelay.core.Tone
import com.pixelrelay.core.WarnCode
import com.pixelrelay.core.WizardIds
import com.pixelrelay.core.WizardProgress
import com.pixelrelay.core.WizardSteps
import com.pixelrelay.core.StepKind
import kotlinx.coroutines.launch

@Composable
fun ReceiverApp() {
    var tab by remember { mutableStateOf(0) }
    var overlay by remember { mutableStateOf<String?>(null) }
    val seen by poll(1000) { Graph.settings.wizardSeen(SettingsStore.ROLE_RECEIVER) }
    var autoShown by remember { mutableStateOf(false) }
    // 첫 실행: 아직 마법사를 본 적이 없으면 마법사를 먼저 연다
    LaunchedEffect(seen) { if (seen == false && !autoShown) { autoShown = true; overlay = "wizard" } }
    if (overlay != null) {
        Scaffold { pad ->
            Column(Modifier.padding(pad).padding(horizontal = 16.dp).fillMaxSize()) {
                when (overlay) {
                    "wizard" -> SetupWizard(SettingsStore.ROLE_RECEIVER) { overlay = null }
                    "newphone" -> NewPhoneScreen { overlay = null }
                    else -> ReceiverUnknown { overlay = null }
                }
            }
        }
        return
    }
    val titles = listOf("홈", "연결된 폰", "설정")
    val tabIcons = listOf(com.pixelrelay.R.drawable.ic_home, com.pixelrelay.R.drawable.ic_link, com.pixelrelay.R.drawable.ic_settings)
    Scaffold(bottomBar = {
        NavigationBar(containerColor = Color.White) {
            titles.forEachIndexed { i, t ->
                NavigationBarItem(selected = tab == i, onClick = { tab = i }, icon = { androidx.compose.material3.Icon(androidx.compose.ui.res.painterResource(tabIcons[i]), contentDescription = t) }, label = { Text(t, maxLines = 1) })
            }
        }
    }) { pad ->
        Column(Modifier.padding(pad).padding(horizontal = 16.dp).fillMaxSize()) {
            when (tab) {
                0 -> ReceiverHome(onNewPhone = { overlay = "newphone" }, onWizard = { overlay = "wizard" }, onUnknown = { overlay = "unknown" })
                1 -> ConnectedPhones(onNewPhone = { overlay = "newphone" })
                else -> ReceiverSettingsScreen(onWizard = { overlay = "wizard" }, onUnknown = { overlay = "unknown" })
            }
        }
    }
}

/** 받는 픽셀 홈이 그리는 값(미리보기도 이 값으로 그린다). */
data class ReceiverHomeUi(
    val kind: String,
    val card: HomeCard,
    val freeText: String,
    val spaceFraction: Float,
    val spaceTone: Tone,
    val cleanupLine: String?,
    val readiness: List<ReadyItem>,
    val warns: List<String>,
    val vanished: Int,
)

@Composable
private fun ReceiverHome(onNewPhone: () -> Unit, onWizard: () -> Unit, onUnknown: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val st by poll(3000) { Graph.receiver.statusBuilder.build() }
    val counts by poll(3000) { Graph.recvLedger.counts() }
    val lastRecv by poll(5000) { Graph.db.recv().lastReceived() ?: 0L }
    val total by poll(30000) { runCatching { StatFs(Environment.getExternalStorageDirectory().absolutePath).totalBytes }.getOrDefault(0L) }
    val auto by poll(1500) { WizardAutoChecks.evaluate(ctx, SettingsStore.ROLE_RECEIVER, WizardSteps.forRole(SettingsStore.ROLE_RECEIVER)) }
    val manual by poll(800) { Graph.settings.wizardManual(SettingsStore.ROLE_RECEIVER) }
    var msg by remember { mutableStateOf("") }
    var showWarns by remember { mutableStateOf(false) }
    var fallback by remember { mutableStateOf<String?>(null) }

    val s = st
    val c = counts
    if (s == null || c == null) { Text("불러오는 중...", Modifier.padding(24.dp)); return }
    val (_, card) = ReceiverHomeStatus.decide(
        ReceiverHomeInput(c.receiving, c.published, s.freeBytes, lastRecv ?: 0L), System.currentTimeMillis(), ::fmtBytes, { t, n -> fmtAgo(t, n) },
    )
    val items = Readiness.items(SettingsStore.ROLE_RECEIVER, WizardProgress(auto.orEmpty(), manual.orEmpty()))
    val warns = s.warnings.filter { it.code != WarnCode.LOW_SPACE }.map { WarnCode.korean(it.code) }.toMutableList()
    if (!s.accessibilityOn) warns += CleanupText.ACCESSIBILITY_OFF
    if (Graph.receiver.driveAuthProblem) warns += "구글 드라이브 인증이 필요합니다(설정 마법사에서 연결)."
    val ui = ReceiverHomeUi(
        card.kind, card, fmtBytes(s.freeBytes), SpaceBar.fraction(s.freeBytes, total ?: 0L), SpaceBar.tone(s.freeBytes),
        CleanupText.resultLine(s.cleanupResult, if (s.cleanupResultAt > 0) fmtAgo(s.cleanupResultAt) else ""),
        items, warns, c.vanished,
    )

    ReceiverHomeContent(
        ui, msg, fallback,
        onWarns = { showWarns = true }, onUnknown = onUnknown, onNewPhone = onNewPhone,
        onTurnOn = { item ->
            val sc = item.step.shortcut
            fallback = null
            when {
                item.step.id == WizardIds.PAIRING -> onNewPhone()
                sc != null -> if (!Shortcuts.open(ctx, sc)) fallback = "바로가기를 열 수 없습니다. ${item.step.fallback}"
                else -> onWizard()   // 권한·구글 계정: 앱 안 설정 마법사에서
            }
        },
        onToggleManual = { item, on -> scope.launch { Graph.settings.setWizardManual(SettingsStore.ROLE_RECEIVER, item.step.id, on) } },
        onAutoClean = {
            scope.launch {
                Graph.receiver.cleanup.startAsync(com.pixelrelay.receiver.CleanupTrigger.UI)
                msg = "자동 공간 확보를 시작했습니다. 결과는 이 화면에 표시됩니다."
            }
        },
        onOpenPhotos = {
            scope.launch {
                msg = when (Graph.receiver.cleanup.openManual()) {
                    com.pixelrelay.core.PhotosOpen.LINK -> "포토의 공간 확보 화면을 열었습니다. '여유 공간 … 확보'를 누르세요. 1시간 안에 사라진 파일만 포토 확인으로 인정됩니다."
                    com.pixelrelay.core.PhotosOpen.LAUNCHER -> "공간 확보 링크가 안 열려 포토 기본 화면을 열었습니다. 포토에서 '기기 공간 확보'를 실행하세요."
                    com.pixelrelay.core.PhotosOpen.FAILED -> "구글 포토 앱을 찾지 못했습니다(기록은 남겼습니다)."
                }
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
}

@Composable
private fun SpaceBarView(fraction: Float, tone: Tone) {
    Box(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(Pr.GraySoft)) {
        Box(Modifier.fillMaxWidth(fraction.coerceIn(0.02f, 1f)).height(8.dp).clip(RoundedCornerShape(4.dp)).background(Pr.strong(tone)))
    }
}

@Composable
fun ReceiverHomeContent(
    ui: ReceiverHomeUi, msg: String, fallback: String?,
    onWarns: () -> Unit, onUnknown: () -> Unit, onNewPhone: () -> Unit,
    onTurnOn: (ReadyItem) -> Unit, onToggleManual: (ReadyItem, Boolean) -> Unit,
    onAutoClean: () -> Unit, onOpenPhotos: () -> Unit,
) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("받는 픽셀", fontSize = 26.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
        if (ui.warns.isNotEmpty()) WarnBanner(ui.warns.first(), ui.warns.size - 1, onWarns)
        if (ui.vanished > 0) WarnBanner("원인 불명 ${ui.vanished}개 — 포토에 올라갔는지 확인하세요", 0, onUnknown)
        BigStatusCard(ui.card, glyphFor(ui.kind))

        WhiteCard {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("남은 공간", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Text(ui.freeText, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
            SpaceBarView(ui.spaceFraction, ui.spaceTone)
            Text(SpaceBar.hint(), fontSize = 12.sp, color = Color(0xFF5F5E5A))
            ui.cleanupLine?.let { Text(it, fontSize = 12.sp, color = Color(0xFF5F5E5A)) }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onAutoClean) { Text("자동 공간 확보 실행", fontSize = 12.sp) }
                TextButton(onClick = onOpenPhotos) { Text("포토에서 직접 확보", fontSize = 12.sp) }
            }
            if (msg.isNotEmpty()) Text(msg, fontSize = 12.sp)
        }

        WhiteCard("준비 상태") {
            ui.readiness.forEach { item ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(if (item.done) "✓" else "▲", color = if (item.done) Pr.Green else Pr.Amber, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Text(item.step.title, Modifier.weight(1f), fontSize = 14.sp)
                    if (!item.done) {
                        if (item.step.kind == StepKind.MANUAL) {
                            Checkbox(checked = false, onCheckedChange = { onToggleManual(item, it) })
                            Text("했어요", fontSize = 12.sp)
                        }
                        TextButton(onClick = { onTurnOn(item) }) { Text("켜기 ›", color = Pr.Blue, fontWeight = FontWeight.Bold) }
                    } else if (item.step.kind == StepKind.MANUAL) {
                        Checkbox(checked = true, onCheckedChange = { onToggleManual(item, it) })
                    }
                }
            }
            fallback?.let { Text(it, fontSize = 12.sp, color = MaterialTheme3Error) }
        }
        BigButton("새 폰 연결", onClick = onNewPhone)
    }
}

private val MaterialTheme3Error = Color(0xFFA32D2D)

// ---------------- 연결된 폰 ----------------

@Composable
private fun ConnectedPhones(onNewPhone: () -> Unit) {
    val devices by poll(3000) { Graph.settings.receiverDevices() }
    val keys by poll(3000) { Graph.settings.receiverKeys().size }
    val lastRecv by poll(5000) { Graph.db.recv().lastReceived() ?: 0L }
    ConnectedPhonesContent(devices.orEmpty(), keys ?: 0, lastRecv ?: 0L, onNewPhone)
}

@Composable
fun ConnectedPhonesContent(devices: List<PairedDevice>, keyCount: Int, lastReceivedAt: Long, onNewPhone: () -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("연결된 폰", fontSize = 26.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
        if (devices.isEmpty() && keyCount == 0) {
            WhiteCard { Text("아직 연결된 폰이 없습니다. 아래 버튼으로 보낼 폰을 연결하세요.") }
        }
        devices.forEach { d ->
            WhiteCard {
                Text(d.name, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text("연결한 때: ${fmtAgo(d.pairedAtMs)}", fontSize = 13.sp, color = Color(0xFF5F5E5A))
            }
        }
        val unnamed = keyCount - devices.size
        if (unnamed > 0) WhiteCard { Text("이름이 기록되지 않은 폰 ${unnamed}대", fontSize = 14.sp); Text("예전 버전에서 연결한 폰입니다.", fontSize = 12.sp, color = Color(0xFF5F5E5A)) }
        Text("마지막으로 받은 사진: ${if (lastReceivedAt > 0) fmtAgo(lastReceivedAt) else "없음"}", fontSize = 13.sp, color = Color(0xFF5F5E5A))
        BigButton("새 폰 연결", onClick = onNewPhone)
    }
}

// ---------------- 새 폰 연결(QR) ----------------

private data class CodeView(val code: String?, val lockedUntil: Long)

@Composable
fun NewPhoneScreen(onBack: () -> Unit) {
    val state by poll(1000) { CodeView(Graph.pairing.currentCode(), Graph.pairing.lockedUntilMs()) }
    val keysNow by poll(1000) { Graph.settings.receiverKeys().size }
    var keysAtOpen by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(Unit) {
        keysAtOpen = Graph.settings.receiverKeys().size
        // 쓸 수 있는 코드가 없으면 하나 새로 만든다(5분·1회용은 PairingManager 가 그대로 지킨다)
        if (Graph.pairing.currentCode() == null) Graph.pairing.newCode()
    }
    val st = state
    val opened = keysAtOpen
    val now = keysNow
    val paired = opened != null && now != null && now > opened
    // 와이파이가 바뀌면(연결·끊김·주소 변경) 주소를 다시 읽어 QR 을 새로 만든다
    val ctx = LocalContext.current
    var host by remember { mutableStateOf(localIpv4()) }
    DisposableEffect(Unit) {
        val cm = ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            private fun refresh() { host = localIpv4() }
            override fun onAvailable(network: android.net.Network) = refresh()
            override fun onLost(network: android.net.Network) = refresh()
            override fun onLinkPropertiesChanged(network: android.net.Network, lp: android.net.LinkProperties) = refresh()
        }
        runCatching { cm.registerDefaultNetworkCallback(cb) }
        onDispose { runCatching { cm.unregisterNetworkCallback(cb) } }
    }
    val code = st?.code
    val curHost = host
    val qr = if (code != null && curHost != null) PairQr.build(curHost, Proto.PORT, code, android.os.Build.MODEL) else null
    NewPhoneContent(
        loaded = st != null, code = code, qrText = qr, noWifi = curHost == null,
        locked = (st?.lockedUntil ?: 0L) > 0, paired = paired,
        onNewCode = { Graph.pairing.newCode(); keysAtOpen = keysNow }, onBack = onBack,
    )
}

@Composable
fun NewPhoneContent(loaded: Boolean, code: String?, qrText: String?, noWifi: Boolean, locked: Boolean, paired: Boolean, onNewCode: () -> Unit, onBack: () -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ 뒤로") }
            Text("새 폰 연결", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
        when {
            paired -> {
                BigStatusCard(HomeCard("PAIRED", "연결됐어요 ✓", "이제 그 폰에서 사진을 보낼 수 있습니다.", Tone.GREEN), "✓")
                OutlinedButton(onClick = onNewCode, modifier = Modifier.fillMaxWidth()) { Text("다른 폰도 연결") }
            }
            !loaded -> Text("불러오는 중...")
            locked -> {
                WhiteCard { Text("틀린 숫자가 5번 입력되어 잠겨 있습니다. 10분 뒤에 다시 시도하세요.", color = Color(0xFFA32D2D)) }
            }
            code == null -> {
                WhiteCard {
                    Text("코드가 만료됐거나 이미 사용됐습니다.", fontWeight = FontWeight.Bold)
                    Text("새 코드를 만들어 다시 연결하세요.", fontSize = 13.sp)
                }
                BigButton("새 코드 만들기", onClick = onNewCode)
            }
            else -> {
                WhiteCard {
                    if (qrText != null) QrImage(qrText, Modifier.padding(8.dp)) else Text(if (noWifi) "와이파이에 연결하면 QR 이 나타납니다." else "")
                    Text("또는 숫자 입력", fontSize = 12.sp, color = Color(0xFF5F5E5A), modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                    Text(PairQr.spaced(code), fontSize = 34.sp, fontWeight = FontWeight.Bold, letterSpacing = 4.sp, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                    Text("5분 동안 유효 · 한 번 쓰면 사라집니다", fontSize = 12.sp, color = Color(0xFF5F5E5A), modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                }
                WhiteCard("보낼 폰에서") {
                    Text("1. 픽셀중계를 설치하고 \"사진을 보낼 폰\"을 고르세요.", fontSize = 13.sp)
                    Text("2. 설정에서 \"픽셀 연결\"을 눌러 \"QR 찍기\"로 이 화면을 찍으세요.", fontSize = 13.sp)
                    Text("3. 끝 — 바로 보내기가 시작됩니다.", fontSize = 13.sp)
                }
                Text("같은 와이파이라면 보낼 폰에 \"이 픽셀과 연결\" 버튼이 자동으로 뜹니다.", fontSize = 12.sp, color = Color(0xFF5F5E5A), modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                if (noWifi) Text("와이파이에 연결돼 있지 않습니다.", color = Color(0xFFA32D2D), fontSize = 12.sp)
            }
        }
    }
}

// ---------------- 설정 ----------------

@Composable
private fun ReceiverSettingsScreen(onWizard: () -> Unit, onUnknown: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val cur by poll(5000) { Graph.receiver.configStore.get() }
    val st by poll(5000) { Graph.receiver.statusBuilder.build() }
    val counts by poll(5000) { Graph.recvLedger.counts() }
    var loaded by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf(QueueMode.IMMEDIATE) }
    var thr by remember { mutableStateOf("10") }
    var res by remember { mutableStateOf("3") }
    var msg by remember { mutableStateOf("") }
    var toolMsg by remember { mutableStateOf("") }
    var details by remember { mutableStateOf(false) }
    LaunchedEffect(cur) {
        val c = cur
        if (c != null && !loaded) { loaded = true; mode = c.queueMode; thr = (c.thresholdBytes / GB).toString(); res = (c.reserveBytes / GB).toString() }
    }
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("설정", fontSize = 26.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
        WhiteCard("준비") {
            Text("권한·배터리·구글 계정·연결을 단계별로 확인합니다.", fontSize = 13.sp)
            OutlinedButton(onClick = onWizard) { Text("설정 마법사 열기") }
            if (st?.accessibilityOn == false) {
                Text(CleanupText.ACCESSIBILITY_OFF, color = Color(0xFFA32D2D), fontSize = 13.sp)
                OutlinedButton(onClick = { Shortcuts.open(ctx, com.pixelrelay.core.Shortcut.ACCESSIBILITY) }) { Text("접근성 설정 열기") }
            }
        }
        WhiteCard("드라이브에서 받는 때") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(mode == QueueMode.IMMEDIATE, { mode = QueueMode.IMMEDIATE }, { Text("바로(2분마다)") })
                FilterChip(mode == QueueMode.CAPACITY, { mode = QueueMode.CAPACITY }, { Text("용량(10분마다)") })
            }
            OutlinedTextField(thr, { thr = it.filter(Char::isDigit) }, label = { Text("용량 문턱(GB)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(res, { res = it.filter(Char::isDigit) }, label = { Text("드라이브 여유(GB)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
            Button(onClick = {
                scope.launch {
                    Graph.receiver.configStore.set(ReceiverConfig(mode, (thr.toLongOrNull() ?: 10L) * GB, (res.toLongOrNull() ?: 3L) * GB))
                    msg = "저장했습니다"
                }
            }) { Text("저장") }
            if (msg.isNotEmpty()) Text(msg)
        }
        WhiteCard("도구") {
            OutlinedButton(onClick = {
                scope.launch {
                    Graph.receiver.commands.handle(RemoteCommand(RemoteCommand.SEND_NOW), remote = false)
                    toolMsg = "지금 받기를 시작합니다"
                }
            }) { Text("지금 받기") }
            OutlinedButton(onClick = onUnknown) { Text("원인 불명 항목 보기${counts?.vanished?.takeIf { it > 0 }?.let { " ($it)" } ?: ""}") }
            if (toolMsg.isNotEmpty()) Text(toolMsg, fontSize = 12.sp)
        }
        WhiteCard("무료 확인 시험 도우미") {
            Text("주력 폰에서 '무료 업로드 확인 시험'을 시작했을 때만 씁니다. 시험 사진이 도착하면 포토를 열어 백업이 끝나길 기다린 뒤 아래 버튼을 누르세요.", fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    if (!Shortcuts.open(ctx, com.pixelrelay.core.Shortcut.OPEN_PHOTOS)) toolMsg = "구글 포토 앱을 찾지 못했습니다."
                }) { Text("포토 열기") }
                Button(onClick = {
                    scope.launch {
                        Graph.recvLedger.putLong(com.pixelrelay.core.TrialSignals.KEY_PHOTOS_DONE, System.currentTimeMillis())
                        toolMsg = "기록했습니다. 주력 폰에 곧 전달됩니다. 이어서 홈의 '포토에서 직접 확보'로 공간 확보 시험을 하세요."
                    }
                }) { Text("포토 백업 완료됐어요") }
            }
        }
        UpdateCard(isSender = false)
        TextButton(onClick = { details = !details }) { Text(if (details) "자세히 ▲" else "자세히 ▼") }
        if (details) {
            val c = counts
            val s = st
            WhiteCard("서버") {
                Text("서버: ${if (Graph.receiver.serverRunning) "동작 중(포트 ${Proto.PORT})" else "멈춤"}")
                Text("주소: ${localIpv4() ?: "와이파이 없음"}")
            }
            WhiteCard("받은 파일") {
                Text("받는 중 ${c?.receiving ?: 0} · 포토 확인 대기(받음) ${c?.published ?: 0}")
                Text("포토 확인됨 ${c?.confirmed ?: 0} · 원인 불명 ${c?.vanished ?: 0} · 실패 ${c?.failed ?: 0}")
            }
            if (s != null) WhiteCard("기기") {
                Text("남은 공간 ${fmtBytes(s.freeBytes)}")
                Text("배터리 ${s.batteryPct}%${if (s.charging) "(충전 중)" else ""} · 온도 ${s.tempC}℃")
                Text("마지막 포토 신호: ${fmtAgo(s.lastPhotosActivityAt)}")
                com.pixelrelay.core.OpenViaText.note(s.cleanupOpenVia)?.let { Text(it) }
            }
        }
    }
}

// ---------------- 원인 불명 ----------------

@Composable
private fun ReceiverUnknown(onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val rows by poll(3000) { Graph.recvLedger.all().filter { it.state == RecvState.VANISHED_UNKNOWN.name } }
    var confirm by remember { mutableStateOf<String?>(null) }
    var confirmAll by remember { mutableStateOf(false) }
    var allMsg by remember { mutableStateOf("") }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ 뒤로") }
            Text("원인 불명 항목", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
        Text("포토 공간 확보 기록 없이 파일이 사라진 항목입니다. 드라이브 사본은 그대로 유지됩니다. 다시 보내기는 보내는 폰에서 합니다.")
        if (rows.orEmpty().isNotEmpty()) {
            Button(onClick = { confirmAll = true }) { Text("모두 포토 확인됨으로 확정(${rows.orEmpty().size}개)") }
        }
        if (allMsg.isNotEmpty()) Text(allMsg)
        rows.orEmpty().forEach { e ->
            WhiteCard {
                Text(e.name); Text(fmtBytes(e.size))
                OutlinedButton(onClick = { confirm = e.sha }) { Text("포토 확인됨으로 확정") }
            }
        }
        if (rows.orEmpty().isEmpty()) Text("없습니다.")
    }
    if (confirmAll) {
        AlertDialog(
            onDismissRequest = { confirmAll = false },
            title = { Text("모두 포토 확인됨으로 확정") },
            text = { Text("원인 불명 ${rows.orEmpty().size}개를 모두 포토 확인됨으로 확정합니다. 먼저 포토 웹(photos.google.com)에서 이 파일들이 원본 화질로 올라가 있는지 확인하세요. 확정하면 드라이브 사본이 영구 삭제됩니다.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmAll = false
                    scope.launch {
                        val r = Graph.receiver.commands.handle(
                            RemoteCommand(RemoteCommand.CONFIRM_ALL_VANISHED, id = java.util.UUID.randomUUID().toString()), remote = false,
                        )
                        allMsg = r.message
                    }
                }) { Text("모두 확정") }
            },
            dismissButton = { TextButton(onClick = { confirmAll = false }) { Text("취소") } },
        )
    }
    confirm?.let { sha ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("포토 확인됨으로 확정") },
            text = { Text("먼저 포토 웹(photos.google.com)에서 이 파일이 원본 화질로 있는지 확인하세요. 확정하면 드라이브 사본이 영구 삭제됩니다.") },
            confirmButton = { TextButton(onClick = { confirm = null; scope.launch { Graph.receiver.confirmer.userConfirm(sha) } }) { Text("확정") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("취소") } },
        )
    }
}

// ---------------- 미리보기 ----------------

private fun previewReadiness(): List<ReadyItem> {
    val steps = WizardSteps.forRole("receiver")
    val undone = setOf(WizardIds.BATTERY)
    return steps.take(4).map { ReadyItem(it, it.id !in undone) }
}

@Preview(showBackground = true, widthDp = 360, heightDp = 800, name = "픽셀 홈")
@Composable
private fun ReceiverHomePreview() {
    PixelTheme {
        val (_, card) = ReceiverHomeStatus.decide(ReceiverHomeInput(0, 39, 15L * GB, System.currentTimeMillis() - 120_000), System.currentTimeMillis(), ::fmtBytes, { t, n -> fmtAgo(t, n) })
        Column(Modifier.padding(16.dp)) {
            ReceiverHomeContent(
                ReceiverHomeUi(card.kind, card, "15.0GB", 0.55f, Tone.TEAL, "마지막 공간 확보 결과: 눌렀음 (3분 전)", previewReadiness(), emptyList(), 0),
                "", null, {}, {}, {}, {}, { _, _ -> }, {}, {},
            )
        }
    }
}

@Preview(showBackground = true, widthDp = 360, heightDp = 800, name = "새 폰 연결")
@Composable
private fun NewPhonePreview() {
    PixelTheme {
        Column(Modifier.padding(16.dp)) {
            NewPhoneContent(true, "482931", PairQr.build("192.168.0.12", Proto.PORT, "482931", "Pixel"), false, false, false, {}, {})
        }
    }
}
