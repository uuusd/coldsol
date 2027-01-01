package org.coldsol.signer

import org.coldsol.signer.crypto.Base58
import org.coldsol.signer.crypto.Bip39
import org.coldsol.signer.crypto.Fingerprint
import org.coldsol.signer.solana.Describer
import org.coldsol.signer.solana.Message
import org.coldsol.signer.solana.Programs
import org.coldsol.signer.solana.Risk
import org.coldsol.signer.ur.KeystoneUr
import org.coldsol.signer.vault.AccountDeriver
import org.coldsol.signer.vault.PathScheme
import org.coldsol.signer.vault.RejectedException
import org.coldsol.signer.vault.Review
import org.coldsol.signer.vault.SignLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger

/** Regression tests for the findings of the security review. */
class AuditFixesTest {
    private val seed = Bip39.toSeed(ABANDON, "")
    private val fp = Fingerprint.master(seed)
    private val accounts = AccountDeriver.derive(seed, PathScheme.BIP44_CHANGE)
    private val me = accounts[0].publicKey
    private val own = accounts.associate { it.address to "this wallet ${it.label}" }
    private val other = ByteArray(32) { 0x31 }
    private val system = Base58.decode(Programs.SYSTEM)

    private fun message(data: ByteArray) = KeystoneUr.SignRequest(null, data, accounts[0].path, fp, null, "test", KeystoneUr.SIGN_TYPE_MESSAGE)
    private fun describe(tx: ByteArray) = Describer(own).describe(Message.parse(tx))

    // #1: a transaction in a format the parser rejects must not be signable as a "message".
    @Test fun unknownTransactionFormatCannotBeSignedAsMessage() {
        // Looks like a future "v1" message: version byte 0x81 followed by data that lists our key.
        val v1 = byteArrayOf(0x81.toByte(), 1, 0, 0, 1) + me + ByteArray(40)
        try { SignLogic.review(message(v1), fp, accounts); fail("must reject") } catch (_: RejectedException) {}
        // Our key anywhere in an opaque blob is enough to refuse.
        try { SignLogic.review(message(ByteArray(7) + me + ByteArray(3)), fp, accounts); fail("must reject") } catch (_: RejectedException) {}
        // The standard off-chain format carries the signer in its header and stays allowed.
        val offchain = byteArrayOf(0xff.toByte()) + "solana offchain".toByteArray() + byteArrayOf(0) + ByteArray(32) + byteArrayOf(0, 1) + me + byteArrayOf(2, 0) + "hi".toByteArray()
        assertTrue(SignLogic.review(message(offchain), fp, accounts) is Review.OffchainMessage)
        // A plain text sign-in message is fine.
        assertTrue(SignLogic.review(message("Sign in to example.com".toByteArray()), fp, accounts) is Review.OffchainMessage)
    }

    // #6: invisible / bidi characters never reach the screen as-is.
    @Test fun spoofingCharactersAreNotRenderedAsText() {
        val rlo = "Send to ‮evil‬ ok".toByteArray()
        assertNull((SignLogic.review(message(rlo), fp, accounts) as Review.OffchainMessage).text)
        assertEquals("a\\u202Eb\\u200Bc", Describer.visible("a‮b​c"))
    }

    // #2: a unit price above 2^63 must not wrap around to a tiny fee.
    @Test fun hugePriorityFeeIsShownAndFlagged() {
        val price = TestTx.u64(-1L) // 2^64 - 1 micro-lamports per CU
        val tx = TestTx(listOf(me), readonlyUnsigned = listOf(Base58.decode(Programs.COMPUTE_BUDGET)))
            .ix(Programs.COMPUTE_BUDGET, emptyList(), byteArrayOf(2) + TestTx.u32(1000))
            .ix(Programs.COMPUTE_BUDGET, emptyList(), byteArrayOf(3) + price).build()
        val s = describe(tx)
        // ceil((2^64 - 1) * 1000 / 10^6) + 5000 base fee; the old code wrapped the price to -1.
        val expected = BigInteger.TWO.pow(64).subtract(BigInteger.ONE).multiply(BigInteger.valueOf(1000))
            .add(BigInteger.valueOf(999_999)).divide(BigInteger.valueOf(1_000_000)).add(BigInteger.valueOf(5000))
        assertEquals(expected, s.estimatedMaxFeeLamports)
        assertTrue(s.warnings.any { it.first == Risk.DANGER })
    }

    // #3: CreateAccount moves SOL and is summarised; unparsed system/token instructions are red.
    @Test fun fundMovingInstructionsAreVisible() {
        val create = TestTx(listOf(me, other), readonlyUnsigned = listOf(system))
            .ix(Programs.SYSTEM, listOf(me, other), TestTx.u32(0) + TestTx.u64(7_000_000_000) + TestTx.u64(0) + system).build()
        val s = describe(create)
        assertEquals("7 SOL", s.headlines.single().amount)
        assertEquals(Risk.WARN, s.instructions.single().risk)

        val transferWithSeed = TestTx(listOf(me), writableUnsigned = listOf(other), readonlyUnsigned = listOf(system))
            .ix(Programs.SYSTEM, listOf(other, me, other), TestTx.u32(11) + TestTx.u64(1)).build()
        assertEquals(Risk.DANGER, describe(transferWithSeed).worstRisk)

        val token = Base58.decode(Programs.TOKEN)
        val mintTo = TestTx(listOf(me), writableUnsigned = listOf(other), readonlyUnsigned = listOf(token))
            .ix(Programs.TOKEN, listOf(other, me), byteArrayOf(26, 1) + TestTx.u64(5)).build()
        assertEquals(Risk.DANGER, describe(mintTo).worstRisk)
    }

    // #5: durable nonce transactions never expire, which must be said out loud.
    @Test fun durableNonceIsWarned() {
        val nonce = ByteArray(32) { 0x41 }
        val sysvar = Base58.decode("SysvarRecentB1ockHashes11111111111111111111")
        val tx = TestTx(listOf(me), writableUnsigned = listOf(nonce, other), readonlyUnsigned = listOf(sysvar, system))
            .ix(Programs.SYSTEM, listOf(nonce, sysvar, me), TestTx.u32(4))
            .ix(Programs.SYSTEM, listOf(me, other), TestTx.u32(2) + TestTx.u64(1)).build()
        val s = describe(tx)
        assertTrue(s.usesDurableNonce)
        assertTrue(s.warnings.any { it.second.contains("Durable Nonce") })
    }
}
