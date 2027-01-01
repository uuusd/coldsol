package org.coldsol.signer

import org.coldsol.signer.crypto.Bip39
import org.coldsol.signer.crypto.Fingerprint
import org.coldsol.signer.ur.KeystoneUr
import org.coldsol.signer.vault.AccountDeriver
import org.coldsol.signer.vault.PathScheme
import org.coldsol.signer.vault.RejectedException
import org.coldsol.signer.vault.Review
import org.coldsol.signer.vault.SignLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** SOL-M1 (2026-12-06 audit): what is signed is shown whole, or refused. */
class MessageReviewTest {
    private val seed = Bip39.toSeed(ABANDON, "")
    private val fp = Fingerprint.master(seed)
    private val accounts = AccountDeriver.derive(seed, PathScheme.BIP44_CHANGE)
    private val me = accounts[0].publicKey
    private val prefix = byteArrayOf(0xff.toByte()) + "solana offchain".toByteArray()

    private fun review(data: ByteArray) = SignLogic.review(
        KeystoneUr.SignRequest(null, data, accounts[0].path, fp, null, "test", KeystoneUr.SIGN_TYPE_MESSAGE), fp, accounts,
    ) as Review.OffchainMessage

    private fun rejected(data: ByteArray) {
        try { review(data); fail("must reject") } catch (_: RejectedException) {}
    }

    private fun u16(n: Int) = byteArrayOf(n.toByte(), (n shr 8).toByte())

    @Test fun longTextIsShownWhole() {
        val text = "Sign in to example.com\n" + "x".repeat(1500)
        val r = review(text.toByteArray())
        assertEquals(text, r.text)
        assertEquals(text.length, r.size)
        assertFalse(r.binary)
    }

    @Test fun tooLongIsRefused() = rejected("y".repeat(2049).toByteArray())

    @Test fun binaryNeedsAcknowledgement() {
        val r = review(byteArrayOf(1, 2, 3, 0, 9))
        assertTrue(r.binary)
        assertEquals("0102030009", r.hex)
    }

    @Test fun currentOffchainLayout() {
        val body = "hello".toByteArray()
        val r = review(prefix + byteArrayOf(0) + ByteArray(32) + byteArrayOf(0, 1) + me + u16(body.size) + body)
        assertEquals("hello", r.text)
        assertNotNull(r.header)
        assertTrue(r.header!!.any { it.first == "Signer" && it.second == accounts[0].address })
    }

    @Test fun agaveOffchainLayout() {
        val body = "hello".toByteArray()
        val r = review(prefix + byteArrayOf(0, 0) + u16(body.size) + body)
        assertEquals("hello", r.text)
    }

    @Test fun malformedOffchainRefused() {
        val body = "hello".toByteArray()
        rejected(prefix + byteArrayOf(0) + ByteArray(32) + byteArrayOf(0, 1) + me + u16(body.size + 9) + body)  // wrong length
        rejected(prefix + byteArrayOf(0) + ByteArray(32) + byteArrayOf(0, 1) + ByteArray(32) { 7 } + u16(body.size) + body) // not our signer
        rejected(prefix + byteArrayOf(1, 0) + u16(body.size) + body) // unknown version
        rejected(prefix + byteArrayOf(0, 9) + u16(body.size) + body) // unknown format
    }
}
