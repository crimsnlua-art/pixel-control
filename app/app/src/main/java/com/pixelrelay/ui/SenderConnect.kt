package com.pixelrelay.ui

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pixelrelay.Graph
import com.pixelrelay.core.PairQr
import com.pixelrelay.core.PairQrResult
import com.pixelrelay.core.Proto
import com.pixelrelay.sender.FailureText
import com.pixelrelay.sender.FoundPixel
import com.pixelrelay.sender.HttpPixelApi
import com.pixelrelay.sender.NsdFinder
import com.pixelrelay.sender.PixelPairing
import kotlinx.coroutines.launch

/** 기존 짝짓기 요청(서버가 1회용 6자리 코드·5분·5회 잠금을 판정한다). QR 도 이 길만 쓴다. */
private suspend fun pairWith(ctx: Context, host: String, port: Int, code: String): String = try {
    val key = PixelPairing.pair(HttpPixelApi.defaultClient(), host, port, code, android.os.Build.MODEL)
    Graph.settings.savePairing(host, key)
    "연결됐어요 ✓ ($host)"
} catch (e: Exception) { "연결 실패: ${FailureText.pairing(e, LocalNetworkPermission.granted(ctx))}" }

/** 보내는 폰의 픽셀 연결 화면: QR 찍기 > 같은 와이파이에서 찾은 픽셀 > 숫자 직접 입력(예비). */
@Composable
fun SenderConnectScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val pairing by poll(2000) { Graph.settings.pairing() }
    var msg by remember { mutableStateOf("") }
    var finding by remember { mutableStateOf(true) }
    var found by remember { mutableStateOf<List<FoundPixel>>(emptyList()) }
    var askFor by remember { mutableStateOf<FoundPixel?>(null) }
    var askCode by remember { mutableStateOf("") }
    var manual by remember { mutableStateOf(false) }
    var host by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var findTick by remember { mutableStateOf(0) }

    LaunchedEffect(findTick) {
        finding = true
        found = try { NsdFinder(ctx).findAll().filter { it.port == Proto.PORT } } catch (e: Exception) { emptyList() }
        finding = false
    }

    Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ 뒤로") }
            Text("픽셀 연결", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }
        WhiteCard {
            Text(if (pairing != null) "연결됨: ${pairing?.host?.ifEmpty { "(주소 자동 탐색)" }}" else "아직 연결하지 않았습니다.", fontWeight = FontWeight.Bold)
            Text("두 폰이 같은 와이파이에 있어야 합니다. 픽셀 앱의 '새 폰 연결' 화면을 열어 두세요.", fontSize = 13.sp)
        }
        BigButton("QR 찍기") {
            QrScan.start(ctx,
                onText = { raw ->
                    when (val r = PairQr.parse(raw, Proto.PORT)) {
                        is PairQrResult.Invalid -> msg = r.reason
                        is PairQrResult.Ok -> {
                            msg = "연결하는 중..."
                            scope.launch { msg = pairWith(ctx, r.data.host, r.data.port, r.data.code) }
                        }
                    }
                },
                onFail = { msg = it },
            )
        }
        if (msg.isNotEmpty()) Text(msg, fontSize = 14.sp, fontWeight = FontWeight.Bold)

        WhiteCard("같은 와이파이에서 찾은 픽셀") {
            if (finding) Text("찾는 중...", fontSize = 13.sp)
            else if (found.isEmpty()) Text("찾지 못했습니다. QR 을 찍거나 아래 숫자 연결을 쓰세요.", fontSize = 13.sp)
            found.forEach { p ->
                Row(
                    Modifier.fillMaxWidth().clickable { askFor = p; askCode = "" }.padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("이 픽셀과 연결", fontWeight = FontWeight.Bold)
                        Text("${p.name} · ${p.host}", fontSize = 12.sp, color = androidx.compose.ui.graphics.Color(0xFF5F5E5A))
                    }
                    Text("›", fontSize = 20.sp, color = Pr.Blue)
                }
            }
            OutlinedButton(onClick = { findTick++ }, enabled = !finding) { Text("다시 찾기") }
        }

        TextButton(onClick = { manual = !manual }) { Text(if (manual) "숫자로 직접 연결 ▲" else "숫자로 직접 연결 ▼") }
        if (manual) {
            WhiteCard {
                Text("픽셀 '새 폰 연결' 화면의 6자리 숫자를 입력하세요.", fontSize = 13.sp)
                OutlinedTextField(host, { host = it.trim() }, label = { Text("픽셀 IP 주소(비우면 자동 찾기)") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(code, { code = it.filter(Char::isDigit).take(6) }, label = { Text("6자리 숫자") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = {
                    scope.launch {
                        msg = "연결하는 중..."
                        msg = try {
                            val h = host.ifEmpty { NsdFinder(ctx).find() ?: error("픽셀을 찾지 못했습니다. IP 를 직접 입력하세요") }
                            pairWith(ctx, h, Proto.PORT, code)
                        } catch (e: Exception) { "연결 실패: ${FailureText.pairing(e, LocalNetworkPermission.granted(ctx))}" }
                    }
                }) { Text("연결하기") }
            }
        }
    }

    askFor?.let { p ->
        AlertDialog(
            onDismissRequest = { askFor = null },
            title = { Text("6자리 숫자 입력") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("픽셀의 '새 폰 연결' 화면에 보이는 숫자입니다.", fontSize = 13.sp)
                    OutlinedTextField(askCode, { askCode = it.filter(Char::isDigit).take(6) }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                TextButton(enabled = askCode.length == 6, onClick = {
                    val c = askCode
                    askFor = null
                    scope.launch { msg = "연결하는 중..."; msg = pairWith(ctx, p.host, p.port, c) }
                }) { Text("연결하기") }
            },
            dismissButton = { TextButton(onClick = { askFor = null }) { Text("취소") } },
        )
    }
}
