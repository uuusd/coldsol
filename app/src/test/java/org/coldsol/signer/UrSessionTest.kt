package org.coldsol.signer

import com.sparrowwallet.hummingbird.Bytewords
import com.sparrowwallet.hummingbird.UR
import com.sparrowwallet.hummingbird.UREncoder
import com.sparrowwallet.hummingbird.fountain.FountainEncoder
import org.coldsol.signer.ur.UrSession
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** SOL-M2 / EVM-M6 (2026-12-06 audit): frames are bounded before they reach the fountain decoder. */
class UrSessionTest {
    private val type = "sol-sign-request"
    private fun session() = UrSession(setOf(type), 4096)
    private val payload = ByteArray(1500) { (it * 7).toByte() }.let { byteArrayOf(0x59, 0x05, 0xdc.toByte()) + it } // CBOR bytes(1500)

    private fun frame(p: FountainEncoder.Part) =
        "ur:$type/${p.seqNum}-${p.seqLen}/" + Bytewords.encode(p.toCborBytes(), Bytewords.Style.MINIMAL)

    @Test fun animatedRequestAssembles() {
        val enc = UREncoder(UR(type, payload), 100, 10, 0)
        val s = session()
        var done: UrSession.Step.Done? = null
        repeat(200) { if (done == null) (s.receive(enc.nextPart()) as? UrSession.Step.Done)?.let { done = it } }
        assertArrayEquals(payload, done!!.ur.cborBytes)
    }

    @Test fun singlePartAssembles() {
        val s = session()
        assertTrue(s.receive(UREncoder(UR(type, payload), 4000, 10, 0).nextPart()) is UrSession.Step.Done)
    }

    @Test fun hugeDeclaredFragmentCountIgnored() {
        val p = FountainEncoder.Part(1, 1_000_000, 4_000_000, 1234, ByteArray(4))
        assertTrue(session().receive(frame(p)) is UrSession.Step.Ignored)
        // Path count agreeing with a modest CBOR count but message larger than allowed.
        val q = FountainEncoder.Part(1, 100, 100 * 100, 1234, ByteArray(100))
        assertTrue(session().receive(frame(q)) is UrSession.Step.Ignored)
    }

    @Test fun inconsistentFragmentShapeIgnored() {
        // 10 fragments of 4 bytes cannot carry a 1000-byte message.
        val p = FountainEncoder.Part(1, 10, 1000, 1234, ByteArray(4))
        assertTrue(session().receive(frame(p)) is UrSession.Step.Ignored)
        // Path says 3 fragments, CBOR says 10.
        val q = FountainEncoder.Part(1, 10, 40, 1234, ByteArray(4))
        val f = frame(q).replace("/1-10/", "/1-3/")
        assertTrue(session().receive(f) is UrSession.Step.Ignored)
    }

    @Test fun otherTypesAndOversizedFramesIgnored() {
        val s = session()
        assertTrue(s.receive("ur:crypto-psbt/" + Bytewords.encode(payload, Bytewords.Style.MINIMAL)) is UrSession.Step.Ignored)
        assertTrue(s.receive("ur:$type/" + "a".repeat(UrSession.MAX_FRAME_CHARS)) is UrSession.Step.Ignored)
        assertTrue(s.receive("hello") is UrSession.Step.Ignored)
        assertTrue(s.receive("ur:$type/1-2/zzzz") is UrSession.Step.Ignored)
    }

    @Test fun endlessFramesResetTheSession() {
        val enc = UREncoder(UR(type, payload), 100, 10, 0)
        val first = enc.nextPart()
        val s = session()
        var reset = false
        repeat(2000) { val r = s.receive(first); if (r is UrSession.Step.Ignored && r.reason.contains("Too many")) reset = true }
        assertTrue(reset)
    }
}
