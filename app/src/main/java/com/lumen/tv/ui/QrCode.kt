package com.lumen.tv.ui

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import android.graphics.Bitmap as AndroidBitmap

/** Pure matrix builder (JVM-safe, unit-tested); the composable only rasterizes. */
fun qrMatrix(content: String, sizePx: Int = 512): com.google.zxing.common.BitMatrix =
    QRCodeWriter().encode(
        content,
        BarcodeFormat.QR_CODE,
        sizePx,
        sizePx,
        mapOf(EncodeHintType.MARGIN to 1),
    )

@Composable
fun QrCode(content: String, modifier: Modifier = Modifier, sizePx: Int = 512) {
    val bitmap: ImageBitmap? = remember(content) {
        if (content.isEmpty()) return@remember null
        val matrix = qrMatrix(content, sizePx)
        val pixels = IntArray(matrix.width * matrix.height)
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                pixels[y * matrix.width + x] =
                    if (matrix.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
        }
        AndroidBitmap.createBitmap(matrix.width, matrix.height, AndroidBitmap.Config.ARGB_8888)
            .also { it.setPixels(pixels, 0, matrix.width, 0, 0, matrix.width, matrix.height) }
            .asImageBitmap()
    }
    if (bitmap != null) {
        Image(bitmap = bitmap, contentDescription = "Pairing QR code", modifier = modifier)
    }
}
