package org.coldsol.signer.ur

import com.sparrowwallet.hummingbird.Bytewords
import com.sparrowwallet.hummingbird.ResultType
import com.sparrowwallet.hummingbird.UR
import com.sparrowwallet.hummingbird.URDecoder
import com.sparrowwallet.hummingbird.fountain.FountainEncoder

/**
 * One scanning session: every QR frame is checked here before it reaches Hummingbird's decoder, which sizes its
 * bookkeeping from the counts a fragment declares. Only the expected UR types, bounded frames, a bounded total
 * message and a bounded number of fragments get through. Not thread-safe: use it from one thread (the camera's
 * analysis thread), never the UI thread.
 */
class UrSession(
    private val allowedTypes: Set<String>,
    private val maxMessageBytes: Int,
) {
    sealed class Step {
        /** The frame was not accepted; [reason] is shown as a hint, scanning continues. */
        class Ignored(val reason: String) : Step()
        class Progress(val fraction: Double) : Step()
        class Done(val ur: UR) : Step()
        class Failed(val message: String) : Step()
    }

    private var decoder = URDecoder()
    private var shape: Triple<Int, Int, Long>? = null
    private var parts = 0
    private var finished = false

    fun receive(frame: String): Step {
        if (finished) return Step.Ignored("Already complete")
        if (frame.length > MAX_FRAME_CHARS) return Step.Ignored("The QR code content is too long")
        val text = frame.trim().lowercase()
        if (!text.startsWith("ur:")) return Step.Ignored("Not a UR QR code")
        val comps = text.substring(3).split('/')
        if (comps.size !in 2..3 || comps[0] !in allowedTypes) return Step.Ignored("Not a signing request QR code")
        val body = comps.last()
        val bytes = try { Bytewords.decode(body, Bytewords.Style.MINIMAL) } catch (_: Exception) { return Step.Ignored("The QR code data is damaged") }
        if (comps.size == 2) {
            if (bytes.size > maxMessageBytes) return Step.Ignored("The signing request is too large")
        } else {
            val (a, b) = comps[1].split('-').takeIf { it.size == 2 } ?: return Step.Ignored("Malformed part number")
            val seqNum = a.toLongOrNull(); val total = b.toIntOrNull()
            if (seqNum == null || total == null || seqNum < 1 || total !in 1..MAX_FRAGMENTS) return Step.Ignored("Number of parts out of range")
            val part = try { CborGuard.check(bytes); FountainEncoder.Part.fromCborBytes(bytes) } catch (_: Exception) { return Step.Ignored("Malformed part") }
            val fragment = part.data.size
            val ok = part.seqNum == seqNum && part.seqLen == total && part.messageLen in 1..maxMessageBytes && fragment > 0 &&
                fragment.toLong() * total >= part.messageLen && fragment.toLong() * (total - 1) < part.messageLen
            if (!ok) return Step.Ignored("The parameters of the parts differ")
            val s = Triple(part.seqLen, part.messageLen, part.checksum)
            if (shape != s) {
                // The online phone restarted the request (or a different QR came into view): start over.
                if (shape != null) reset()
                shape = s
            }
            if (++parts > total * PART_BUDGET_FACTOR + PART_BUDGET_EXTRA) {
                reset()
                return Step.Ignored("Too many parts were received, so scanning started again. Keep pointing at the same QR code")
            }
        }
        try { decoder.receivePart(text) } catch (_: Exception) { return Step.Ignored("The QR code data is damaged") } catch (_: OutOfMemoryError) { reset(); return Step.Ignored("Abnormal QR code data") }
        val result = decoder.result ?: return Step.Progress(decoder.estimatedPercentComplete)
        finished = true
        return if (result.type == ResultType.SUCCESS) Step.Done(result.ur) else Step.Failed(result.error ?: "The QR code could not be decoded")
    }

    private fun reset() {
        decoder = URDecoder(); shape = null; parts = 0
    }

    companion object {
        /** A QR code holds at most 4296 alphanumeric characters. */
        const val MAX_FRAME_CHARS = 4300
        const val MAX_FRAGMENTS = 1024
        private const val PART_BUDGET_FACTOR = 20
        private const val PART_BUDGET_EXTRA = 200
    }
}
