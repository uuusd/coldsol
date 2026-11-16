package org.coldsol.signer

import co.nstant.`in`.cbor.CborEncoder
import co.nstant.`in`.cbor.model.Array as CborArray
import co.nstant.`in`.cbor.model.ByteString
import co.nstant.`in`.cbor.model.Map as CborMap
import co.nstant.`in`.cbor.model.SimpleValue
import co.nstant.`in`.cbor.model.SimpleValueType
import co.nstant.`in`.cbor.model.UnsignedInteger
import org.coldsol.signer.crypto.Fingerprint
import org.coldsol.signer.ur.CborGuard
import org.coldsol.signer.ur.KeystoneUr
import org.coldsol.signer.vault.AccountDeriver
import org.coldsol.signer.vault.PathScheme
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Random

/** Hostile QR payloads: no OutOfMemoryError, no process-wide CBOR state left behind (audit 2026-11-16). */
class CborGuardTest {
    private val seed = org.coldsol.signer.crypto.Bip39.toSeed(ABANDON, "")
    private val fp = Fingerprint.master(seed)
    private val accounts = AccountDeriver.derive(seed, PathScheme.BIP44_CHANGE)

    private fun request(): ByteArray {
        val comps = CborArray()
        accounts[0].path.components.forEach { comps.add(UnsignedInteger(it.toLong())); comps.add(SimpleValue(SimpleValueType.TRUE)) }
        val kp = CborMap().put(UnsignedInteger(1), comps).put(UnsignedInteger(2), UnsignedInteger(java.math.BigInteger(1, fp).toLong()))
        kp.setTag(304)
        val map = CborMap()
            .put(UnsignedInteger(1), ByteString(ByteArray(16) { it.toByte() }).also { it.setTag(37) })
            .put(UnsignedInteger(2), ByteString(ByteArray(100) { 1 }))
            .put(UnsignedInteger(3), kp)
            .put(UnsignedInteger(6), UnsignedInteger(1))
        return ByteArrayOutputStream().also { CborEncoder(it).encode(map) }.toByteArray()
    }

    private fun hex(h: String) = h.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun hostileLengthsRejected() {
        for (h in listOf("a1027a7fffffff", "a1025b00000000ffffffff00", "9b00000000ffffffff", "a1025f4100ff", "bf01ff", "d90130f5")) {
            try { KeystoneUr.decodeSignRequest(hex(h)); fail("accepted $h") } catch (_: IllegalArgumentException) {}
        }
        try { CborGuard.check(ByteArray(100) { 0x81.toByte() } + byteArrayOf(0)); fail() } catch (_: IllegalArgumentException) {}
        val ok = KeystoneUr.decodeSignRequest(request())
        assertEquals(accounts[0].path, ok.path)
    }

    @Test fun fuzzLeavesNoState() {
        val sync = KeystoneUr.encodeMultiAccounts(fp, accounts.map { it.path to it.publicKey })
        val base = request()
        val rnd = Random(3)
        repeat(100_000) {
            val m = base.copyOf().also { b -> repeat(1 + rnd.nextInt(4)) { b[rnd.nextInt(b.size)] = rnd.nextInt(256).toByte() } }
            try { KeystoneUr.decodeSignRequest(m) } catch (_: Exception) {}
        }
        assertEquals(null, SimpleValue.TRUE.tag)
        assertEquals(null, SimpleValue.FALSE.tag)
        assertArrayEquals(sync, KeystoneUr.encodeMultiAccounts(fp, accounts.map { it.path to it.publicKey }))
    }
}
