package com.pixelrelay.ui

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** QR 한 장 그리기(zxing 으로 만든 행렬을 그대로 칠한다). 글자가 너무 길어 못 만들면 아무것도 그리지 않는다. */
@Composable
fun QrImage(text: String, modifier: Modifier = Modifier) {
    val matrix = remember(text) {
        runCatching {
            QRCodeWriter().encode(
                text, BarcodeFormat.QR_CODE, 0, 0,
                mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 1, EncodeHintType.CHARACTER_SET to "UTF-8"),
            )
        }.getOrNull()
    }
    Canvas(modifier.fillMaxWidth().aspectRatio(1f).background(Color.White)) {
        val m = matrix ?: return@Canvas
        val cell = size.width / m.width
        for (y in 0 until m.height) for (x in 0 until m.width) {
            if (m[x, y]) drawRect(Color.Black, Offset(x * cell, y * cell), Size(cell + 0.5f, cell + 0.5f))
        }
    }
}

/** Google 코드 스캐너(카메라 권한 불필요)로 QR 한 장을 읽는다. 결과 글자 또는 실패 이유를 콜백으로 준다. */
object QrScan {
    fun start(ctx: Context, onText: (String) -> Unit, onFail: (String) -> Unit) {
        val opts = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(ctx, opts).startScan()
            .addOnSuccessListener { b ->
                val raw = b.rawValue
                if (raw.isNullOrEmpty()) onFail("QR 코드를 읽지 못했습니다.") else onText(raw)
            }
            .addOnCanceledListener { /* 사용자가 닫음: 아무 일 없음 */ }
            .addOnFailureListener { onFail("QR 읽기를 열지 못했습니다. 아래 숫자 연결을 쓰세요.") }
    }
}
