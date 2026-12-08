package com.lumen.tv

import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.lumen.tv.ui.qrMatrix
import org.junit.Assert.assertEquals
import org.junit.Test

/** QR round-trip: the verify URL must decode back byte-identical. */
class QrCodeTest {
    @Test
    fun matrixRoundTripsContent() {
        val content = "http://192.168.1.50:8080/pair?code=ABCD-EFGH"
        val matrix = qrMatrix(content, 256)
        val pixels = IntArray(matrix.width * matrix.height)
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                pixels[y * matrix.width + x] =
                    if (matrix.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            }
        }
        val source = RGBLuminanceSource(matrix.width, matrix.height, pixels)
        val decoded = MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(source)))
        assertEquals(content, decoded.text)
    }
}
