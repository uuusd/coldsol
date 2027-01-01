package org.coldsol.signer

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.EncodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.coldsol.signer.ur.QrReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class QrReaderTest {
    private val w = 1280
    private val h = 960

    // As dense as Solflare's: 752 characters, 77 x 77, lowest error correction.
    private val text = "UR:SOL-SIGN-REQUEST/" + Random(1).let { r -> String(CharArray(732) { 'A' + r.nextInt(26) }) }

    private fun picture(sigma: Double, seed: Long): ByteArray {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 0, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L))
        assertEquals(77, m.width)
        val dot = 7
        val left = (w - 77 * dot) / 2
        val top = (h - 77 * dot) / 2
        val rnd = Random(seed)
        return ByteArray(w * h) { i ->
            val x = Math.floorDiv(i % w - left, dot)
            val y = Math.floorDiv(i / w - top, dot)
            val black = x in 0 until 77 && y in 0 until 77 && m[x, y]
            ((if (black) 80 else 170) + rnd.nextGaussian() * sigma).toInt().coerceIn(0, 255).toByte()
        }
    }

    private fun oneWay(y: ByteArray): String? =
        try { QRCodeReader().decode(BinaryBitmap(HybridBinarizer(PlanarYUVLuminanceSource(y, w, h, 0, 0, w, h, false)))).text } catch (_: ReaderException) { null }

    @Test fun readsCleanPictureAndIgnoresEmptyOne() {
        val reader = QrReader()
        assertNull(reader.read(ByteArray(w * h) { -1 }, w, h))
        assertEquals(text, reader.read(picture(0.0, 0), w, h))
        assertNull(reader.read(ByteArray(7 * 5) { -1 }, 7, 5))
    }

    @Test fun noisyPicturesAreReadMoreOften() {
        var before = 0
        var now = 0
        for (sigma in listOf(10.0, 15.0, 20.0)) for (seed in 0L until 8L) {
            val y = picture(sigma, seed)
            oneWay(y)?.let { assertEquals(text, it); before++ }
            val reader = QrReader()
            // Two pictures, so that both second attempts had their turn. Whatever is read must be exact.
            (reader.read(y, w, h) ?: reader.read(y, w, h))?.let { assertEquals(text, it); now++ }
        }
        println("noisy pictures read: $before before, $now now, of 24")
        assertTrue("$before before, $now now", now >= 20 && now > before)
    }
}
