package org.coldsol.signer.ur

import com.google.zxing.BarcodeFormat
import com.google.zxing.Binarizer
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/**
 * Reads a QR code from one camera picture (8-bit brightness, row by row). Solflare shows a dense still QR code that a
 * slightly noisy picture often fails to decode, so a failed picture gets one second attempt: in turn with a single
 * black/white threshold for the whole picture, or at half size, which averages the noise away. The QR error
 * correction checks every attempt alike. Not thread-safe.
 */
class QrReader {
    private val reader = QRCodeReader()
    private val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))
    private var halfNext = false

    fun read(y: ByteArray, w: Int, h: Int): String? {
        decode(HybridBinarizer(source(y, w, h)))?.let { return it }
        val half = halfNext
        halfNext = !halfNext
        return decode(if (half) HybridBinarizer(source(halved(y, w, h), w / 2, h / 2)) else GlobalHistogramBinarizer(source(y, w, h)))
    }

    private fun source(y: ByteArray, w: Int, h: Int) = PlanarYUVLuminanceSource(y, w, h, 0, 0, w, h, false)

    private fun decode(binarizer: Binarizer): String? =
        try { reader.decode(BinaryBitmap(binarizer), hints).text } catch (_: ReaderException) { null } finally { reader.reset() }

    private fun halved(y: ByteArray, w: Int, h: Int): ByteArray {
        val hw = w / 2
        val out = ByteArray(hw * (h / 2))
        for (row in 0 until h / 2) {
            val a = 2 * row * w
            val b = a + w
            for (col in 0 until hw) {
                val i = 2 * col
                val sum = (y[a + i].toInt() and 255) + (y[a + i + 1].toInt() and 255) + (y[b + i].toInt() and 255) + (y[b + i + 1].toInt() and 255)
                out[row * hw + col] = (sum / 4).toByte()
            }
        }
        return out
    }
}
