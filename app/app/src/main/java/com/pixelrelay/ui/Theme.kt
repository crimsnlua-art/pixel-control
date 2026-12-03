package com.pixelrelay.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pixelrelay.core.HomeCard
import com.pixelrelay.core.Tone

/** 시안(redesign_v1)의 색. 기본 파랑 #185FA5. */
object Pr {
    val Blue = Color(0xFF185FA5)
    val BlueSoft = Color(0xFFE6F1FB)
    val Teal = Color(0xFF1D9E75)
    val TealDark = Color(0xFF0F6E56)
    val TealSoft = Color(0xFFE1F5EE)
    val Green = Color(0xFF639922)
    val GreenDark = Color(0xFF3B6D11)
    val GreenSoft = Color(0xFFEAF3DE)
    val Amber = Color(0xFFEF9F27)
    val AmberDark = Color(0xFF854F0B)
    val AmberSoft = Color(0xFFFAEEDA)
    val Red = Color(0xFFD64545)
    val RedSoft = Color(0xFFFCEBEB)
    val Gray = Color(0xFFB4B2A9)
    val GraySoft = Color(0xFFF1EFE8)
    val Page = Color(0xFFF7F8FA)

    fun strong(t: Tone): Color = when (t) {
        Tone.BLUE -> Blue; Tone.TEAL -> Teal; Tone.GREEN -> Green; Tone.AMBER -> Amber; Tone.RED -> Red; Tone.GRAY -> Gray
    }

    fun text(t: Tone): Color = when (t) {
        Tone.BLUE -> Blue; Tone.TEAL -> TealDark; Tone.GREEN -> GreenDark; Tone.AMBER -> AmberDark; Tone.RED -> Color(0xFFA32D2D); Tone.GRAY -> Color(0xFF5F5E5A)
    }

    fun soft(t: Tone): Color = when (t) {
        Tone.BLUE -> BlueSoft; Tone.TEAL -> TealSoft; Tone.GREEN -> GreenSoft; Tone.AMBER -> AmberSoft; Tone.RED -> RedSoft; Tone.GRAY -> GraySoft
    }
}

@Composable
fun PixelTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = Pr.Blue,
            onPrimary = Color.White,
            primaryContainer = Pr.BlueSoft,
            onPrimaryContainer = Pr.Blue,
            secondary = Pr.TealDark,
            secondaryContainer = Pr.TealSoft,
            background = Pr.Page,
            surface = Color.White,
            error = Color(0xFFA32D2D),
        ),
        content = content,
    )
}

/** 맨 위 큰 상태 카드. */
@Composable
fun BigStatusCard(card: HomeCard, glyph: String, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Pr.soft(card.tone)).padding(horizontal = 20.dp, vertical = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(glyph, fontSize = 34.sp, color = Pr.text(card.tone), fontWeight = FontWeight.Bold)
        Text(card.title, fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Pr.text(card.tone), textAlign = TextAlign.Center)
        Text(card.detail, fontSize = 14.sp, color = Pr.text(card.tone).copy(alpha = 0.85f), textAlign = TextAlign.Center)
        card.progress?.let { p ->
            Box(Modifier.padding(top = 6.dp).fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(Color.White.copy(alpha = 0.7f))) {
                Box(Modifier.fillMaxWidth(p.coerceIn(0f, 1f)).height(8.dp).clip(RoundedCornerShape(4.dp)).background(Pr.strong(card.tone)))
            }
        }
    }
}

/** 상태 카드 위 큰 글자 표시. */
fun glyphFor(kind: String): String = when (kind) {
    "SENDING", "QUEUED" -> "↑"
    "NOT_PAIRED", "PIXEL_OFFLINE", "NEEDS_CHECK" -> "!"
    "AT_PIXEL" -> "●"
    "RESEND_WAIT" -> "…"
    "PIXEL_FULL", "LOW_SPACE" -> "▲"
    "WAIT_WIFI" -> "…"
    "SCANNING" -> "…"
    "ALL_DONE", "ALL_CLEAN" -> "✓"
    "RECEIVING", "UPLOADING" -> "☁"
    else -> ""
}

@Composable
fun BigButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick, modifier = modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Pr.Blue),
    ) { Text(text, fontSize = 17.sp, fontWeight = FontWeight.Bold) }
}

/** 흰 바탕 카드(제목 + 내용). */
@Composable
fun WhiteCard(title: String? = null, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Color.White).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (title != null) Text(title, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        content()
    }
}

/** 3단계 줄 한 칸. */
@Composable
fun StepLine(title: String, detail: String, count: Int, tone: Tone, icon: Int, last: Boolean) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(Pr.soft(tone)), contentAlignment = Alignment.Center) {
            androidx.compose.material3.Icon(androidx.compose.ui.res.painterResource(icon), contentDescription = title, tint = Pr.text(tone), modifier = Modifier.size(22.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            Text(detail, fontSize = 12.sp, color = Color(0xFF5F5E5A))
        }
        Text(com.pixelrelay.core.fmtCount(count), fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Pr.text(tone))
    }
}

/** 경고 한 줄 배너(있을 때만). 누르면 onClick. */
@Composable
fun WarnBanner(text: String, extra: Int, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Pr.AmberSoft).clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("▲", color = Pr.Amber, fontSize = 16.sp)
        Text(text + if (extra > 0) " 외 ${extra}건" else "", Modifier.weight(1f), fontSize = 13.sp, color = Pr.AmberDark, maxLines = 2)
        Text("›", color = Pr.AmberDark, fontSize = 18.sp, fontWeight = FontWeight.Bold)
    }
}
