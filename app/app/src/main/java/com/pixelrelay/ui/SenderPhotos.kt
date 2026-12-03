package com.pixelrelay.ui

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pixelrelay.Graph
import com.pixelrelay.core.ConfirmAllText
import com.pixelrelay.core.PhotoBadge
import com.pixelrelay.core.PhotoBadges
import com.pixelrelay.core.PhotoFilter
import com.pixelrelay.core.RemoteCommand
import com.pixelrelay.core.SendState
import com.pixelrelay.core.db.SendEntry
import com.pixelrelay.core.fmtCount
import com.pixelrelay.sender.FailureText
import com.pixelrelay.sender.SenderScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** MediaStore 썸네일 캐시(화면에 보이는 칸만 읽고, 최근 것은 메모리에 둔다). */
object ThumbCache {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    suspend fun get(ctx: Context, uri: String): Bitmap? {
        cache.get(uri)?.let { return it }
        val bmp = withContext(Dispatchers.IO) {
            runCatching { ctx.contentResolver.loadThumbnail(Uri.parse(uri), Size(256, 256), null) }.getOrNull()
        }
        if (bmp != null) cache.put(uri, bmp)
        return bmp
    }
}

@Composable
private fun Thumb(entry: SendEntry, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val bmp by produceState<ImageBitmap?>(null, entry.uri) { value = ThumbCache.get(ctx, entry.uri)?.asImageBitmap() }
    Box(modifier.background(Color(0xFFE4E2DA))) {
        bmp?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}

@Composable
fun BadgeDot(b: PhotoBadge, size: Int = 22) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(Pr.strong(b.tone)), contentAlignment = Alignment.Center) {
        Text(b.glyph, color = Color.White, fontSize = (size * 0.55f).sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun SenderPhotos() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val entries by poll(3000) { Graph.db.send().all() }
    var sel by remember { mutableStateOf(PhotoFilter.ALL) }
    var detail by remember { mutableStateOf<SendEntry?>(null) }
    var confirmSha by remember { mutableStateOf<String?>(null) }
    var confirmAll by remember { mutableStateOf(false) }
    var allMsg by remember { mutableStateOf("") }
    val confirmState by poll(3000) { Graph.confirmAllTracker.state() }

    val all = entries.orEmpty()
    val counts = remember(all) { PhotoFilter.counts(all.map { it.state }) }
    val shown = remember(all, sel) { all.filter { sel.matches(it.state) }.sortedByDescending { it.takenAt } }
    val unknownCount = all.count { it.state == "VANISHED_UNKNOWN" }

    PhotosContent(
        filter = sel, counts = counts, onFilter = { sel = it },
        extra = {
            if (sel == PhotoFilter.PROBLEM && unknownCount > 0) {
                OutlinedButton(onClick = { confirmAll = true }, modifier = Modifier.padding(bottom = 6.dp)) { Text("원인 불명 ${unknownCount}개 모두 확정") }
            }
            val unknownLeft = unknownCount
            val resultLine = confirmState?.let { ConfirmAllText.line(it.id, it.sentAt, it.hasResult, it.ok, it.msg, unknownLeft, System.currentTimeMillis()) }
            if (resultLine != null) Text(resultLine, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            else if (allMsg.isNotEmpty()) Text(allMsg, fontSize = 12.sp)
        },
    ) {
        LazyVerticalGrid(
            GridCells.Fixed(3), Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            items(shown, key = { it.sha }) { e ->
                Box(Modifier.aspectRatio(1f).clickable { detail = e }) {
                    Thumb(e, Modifier.fillMaxSize())
                    PhotoBadges.of(e.state)?.let { Box(Modifier.align(Alignment.BottomEnd).padding(5.dp)) { BadgeDot(it) } }
                }
            }
        }
    }

    detail?.let { e ->
        // 목록이 갱신돼도 같은 사진의 최신 상태를 본다
        val now = all.firstOrNull { it.sha == e.sha } ?: e
        val badge = PhotoBadges.of(now.state)
        AlertDialog(
            onDismissRequest = { detail = null },
            title = { Text(now.name + if (now.trial) " [시험]" else "", fontSize = 16.sp) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        badge?.let { BadgeDot(it, 26) }
                        Text(badge?.label ?: stateLabel(now.state), fontWeight = FontWeight.Bold)
                    }
                    Text(PhotoBadges.explain(now.state, now.reason?.let { FailureText.displayReason(it) }))
                    Text("${fmtBytes(now.size)}${if (now.attempts > 0) " · 시도 ${now.attempts}회" else ""}", fontSize = 12.sp)
                    if (now.state == "VANISHED_UNKNOWN") {
                        OutlinedButton(onClick = { confirmSha = now.sha; detail = null }) { Text("포토 확인됨으로 확정") }
                        OutlinedButton(onClick = {
                            scope.launch {
                                // 영속 기록(RESEND_PENDING + commandId)만 하고, 명령은 엔진이 보낸다.
                                // 픽셀이 RESEND_REQUESTED 로 확인해 준 뒤에만 WAITING 이 되어 다시 보낸다.
                                Graph.senderLedger.requestResend(now.sha)
                                SenderScheduler.runNow(Graph.app, false)
                            }
                            detail = null
                        }) { Text("다시 보내기") }
                    }
                    if (now.state == "FAILED") {
                        OutlinedButton(onClick = {
                            scope.launch { Graph.senderLedger.retryFailed(now.sha); SenderScheduler.runNow(Graph.app, false) }
                            detail = null
                        }) { Text("다시 시도") }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { detail = null }) { Text("닫기") } },
        )
    }

    if (confirmAll) {
        AlertDialog(
            onDismissRequest = { confirmAll = false },
            title = { Text("모두 포토 확인됨으로 확정") },
            text = { Text("원인 불명 항목을 모두 포토 확인됨으로 확정합니다. 먼저 포토 웹(photos.google.com)에서 이 파일들이 원본 화질로 올라가 있는지 확인하세요. 확정하면 드라이브 사본이 영구 삭제됩니다.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmAll = false
                    scope.launch {
                        allMsg = try {
                            // 이 폰 장부는 직접 바꾸지 않는다: 픽셀이 실제로 확정한 항목만 픽셀 장부 동기화(LAN·드라이브)로 반영된다.
                            val id = java.util.UUID.randomUUID().toString()
                            Graph.confirmAllTracker.started(id)   // 같은 id 의 처리 결과를 픽셀 상태에서 찾아 보여 준다
                            val route = try { Graph.senderCommands.send(RemoteCommand(RemoteCommand.CONFIRM_ALL_VANISHED, id = id)) }
                            catch (e: Exception) { Graph.confirmAllTracker.clear(); throw e }
                            SenderScheduler.runNow(Graph.app, false)   // 픽셀 장부 변화를 바로 받아 온다
                            "픽셀에 모두 확정 요청을 보냈습니다($route). 픽셀이 확정한 항목만 동기화되어 반영됩니다."
                        } catch (e: Exception) { "픽셀에 명령을 보내지 못했습니다: ${FailureText.korean(e, LocalNetworkPermission.granted(ctx))}" }
                    }
                }) { Text("모두 확정") }
            },
            dismissButton = { TextButton(onClick = { confirmAll = false }) { Text("취소") } },
        )
    }
    confirmSha?.let { sha ->
        AlertDialog(
            onDismissRequest = { confirmSha = null },
            title = { Text("포토 확인됨으로 확정") },
            text = { Text("먼저 포토 웹(photos.google.com)에서 이 파일이 원본 화질로 올라가 있는지 확인하세요. 확정하면 드라이브 사본이 영구 삭제됩니다.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmSha = null
                    scope.launch {
                        Graph.senderLedger.tryTransition(sha, SendState.PHOTOS_CONFIRMED)
                        runCatching { Graph.senderCommands.send(RemoteCommand(RemoteCommand.CONFIRM_VANISHED, sha = sha)) }
                    }
                }) { Text("확정") }
            },
            dismissButton = { TextButton(onClick = { confirmSha = null }) { Text("취소") } },
        )
    }
}

/** 사진 탭의 틀(제목·필터 칩·범례·목록 자리). 미리보기도 이 틀을 쓴다. */
@Composable
fun PhotosContent(
    filter: PhotoFilter, counts: Map<PhotoFilter, Int>, onFilter: (PhotoFilter) -> Unit,
    extra: @Composable () -> Unit = {}, grid: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Text("사진", fontSize = 26.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp, bottom = 8.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(PhotoFilter.values().toList()) { f ->
                FilterChip(selected = filter == f, onClick = { onFilter(f) }, label = { Text("${f.label} ${fmtCount(counts[f] ?: 0)}") })
            }
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            PhotoBadge.values().forEach { b ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    BadgeDot(b, 14)
                    Text(b.label, fontSize = 10.sp, color = Color(0xFF5F5E5A))
                }
            }
        }
        extra()
        grid()
    }
}

@Preview(showBackground = true, widthDp = 360, heightDp = 760, name = "보내는 폰 사진")
@Composable
private fun PhotosPreview() {
    PixelTheme {
        val badges = listOf(PhotoBadge.UPLOADED, PhotoBadge.UPLOADED, PhotoBadge.AT_PIXEL, PhotoBadge.SENDING, PhotoBadge.PENDING, PhotoBadge.PROBLEM)
        val colors = listOf(0xFFC9B79C, 0xFF9DB0C8, 0xFFC99AA4, 0xFFA8C69F, 0xFFD9C48E, 0xFF9CC8C3, 0xFFB7A8D4, 0xFFC9A79E, 0xFFA3B5A0)
        Column(Modifier.padding(horizontal = 16.dp)) {
            PhotosContent(
                PhotoFilter.ALL, mapOf(PhotoFilter.ALL to 1543, PhotoFilter.WAITING to 213, PhotoFilter.PIXEL to 39, PhotoFilter.UPLOADED to 1291, PhotoFilter.PROBLEM to 0), {},
            ) {
                LazyVerticalGrid(GridCells.Fixed(3), Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    items(colors.size) { i ->
                        Box(Modifier.aspectRatio(1f).background(Color(colors[i]))) {
                            Box(Modifier.align(Alignment.BottomEnd).padding(5.dp)) { BadgeDot(badges[i % badges.size]) }
                        }
                    }
                }
            }
        }
    }
}
