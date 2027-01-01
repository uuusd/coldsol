package org.coldsol.signer

import org.coldsol.signer.crypto.Base58
import org.coldsol.signer.crypto.Bip39
import org.coldsol.signer.solana.Describer
import org.coldsol.signer.solana.Message
import org.coldsol.signer.solana.Pda
import org.coldsol.signer.solana.Programs
import org.coldsol.signer.solana.RecipientStatus
import org.coldsol.signer.solana.Risk
import org.coldsol.signer.vault.AccountDeriver
import org.coldsol.signer.vault.PathScheme
import org.coldsol.signer.vault.UnlockSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression tests for the third review (0.5.0). */
class AuditRound3Test {
    private val accounts = AccountDeriver.derive(Bip39.toSeed(ABANDON, ""), PathScheme.BIP44_CHANGE)
    private val me = accounts[0].publicKey
    private val own = accounts.associate { it.address to "this wallet ${it.label}" }
    private val friend = Base58.decode("5omQJtDUHA3gMFdHEQg1zZSvcBUVzey5WaKWYRmqF1Vj")
    private val usdc = Base58.decode("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
    private val token = Base58.decode(Programs.TOKEN)
    private val system = Base58.decode(Programs.SYSTEM)
    private val stakeProg = Base58.decode(Programs.STAKE)

    private fun describe(tx: ByteArray) = Describer(own).describe(Message.parse(tx))
    private fun ata(owner: ByteArray) = Base58.decode(Pda.associatedTokenAccount(Base58.encode(owner), Base58.encode(usdc), Programs.TOKEN))
    private val transferChecked = byteArrayOf(12) + TestTx.u64(1_000_000) + byteArrayOf(6)

    // A compromised online phone swaps the destination for the attacker's existing token account: a yellow card
    // was not enough, signing must need either a typed-in match or an explicit tick.
    @Test fun unverifiedTokenRecipientNeedsAcknowledgement() {
        val dst = ata(friend)
        val tx = TestTx(listOf(me), writableUnsigned = listOf(ata(me), dst), readonlyUnsigned = listOf(usdc, token))
            .ix(Programs.TOKEN, listOf(ata(me), usdc, dst, me), transferChecked).build()
        val s = describe(tx)
        assertEquals(Risk.WARN, s.worstRisk)
        assertTrue(s.needsAcknowledgement(emptySet()))
        // Typing the friend's wallet (which derives to dst) clears the requirement.
        assertFalse(s.needsAcknowledgement(setOf(Base58.encode(dst))))
    }

    @Test fun plainSolTransferNeedsNoAcknowledgementButIsNotCalledVerified() {
        val tx = TestTx(listOf(me), writableUnsigned = listOf(friend), readonlyUnsigned = listOf(system))
            .ix(Programs.SYSTEM, listOf(me, friend), TestTx.u32(2) + TestTx.u64(1_000_000_000)).build()
        val s = describe(tx)
        assertEquals(RecipientStatus.DIRECT, s.headlines.single().status)
        assertFalse(s.needsAcknowledgement(emptySet()))

        val toSelf = TestTx(listOf(me), writableUnsigned = listOf(accounts[1].publicKey), readonlyUnsigned = listOf(system))
            .ix(Programs.SYSTEM, listOf(me, accounts[1].publicKey), TestTx.u32(2) + TestTx.u64(1)).build()
        assertEquals(RecipientStatus.SELF, describe(toSelf).headlines.single().status)
    }

    @Test fun createAccountForUnknownProgramNeedsAcknowledgement() {
        val fresh = ByteArray(32) { 0x44 }
        val tx = TestTx(listOf(me, fresh), readonlyUnsigned = listOf(system))
            .ix(Programs.SYSTEM, listOf(me, fresh), TestTx.u32(0) + TestTx.u64(5_000_000_000) + TestTx.u64(0) + ByteArray(32) { 9 }).build()
        assertTrue(describe(tx).needsAcknowledgement(emptySet()))
    }

    // A lockup timestamp beyond java.time's range threw DateTimeException and rejected the whole request.
    @Test fun outOfRangeLockupDoesNotBreakTheReview() {
        val stake = ByteArray(32) { 3 }
        val data = TestTx.u32(0) + me + me + TestTx.u64(Long.MAX_VALUE) + TestTx.u64(0) + me
        val tx = TestTx(listOf(me), writableUnsigned = listOf(stake), readonlyUnsigned = listOf(stakeProg))
            .ix(Programs.STAKE, listOf(stake), data).build()
        val s = describe(tx)
        assertTrue(s.instructions.single().fields.any { it.label == "Locked until" && it.value.contains("outside the displayable range") })
    }

    @Test fun lockupHeldByAStrangerIsDanger() {
        val stake = ByteArray(32) { 3 }
        fun init(custodian: ByteArray) = TestTx(listOf(me), writableUnsigned = listOf(stake), readonlyUnsigned = listOf(stakeProg))
            .ix(Programs.STAKE, listOf(stake), TestTx.u32(0) + me + me + TestTx.u64(1_893_456_000) + TestTx.u64(0) + custodian).build()
        assertEquals(Risk.DANGER, describe(init(friend)).worstRisk)
        assertEquals(Risk.WARN, describe(init(me)).worstRisk)
    }

    @Test fun initializeAccount3ShowsOwner() {
        val acct = ByteArray(32) { 5 }
        val tx = TestTx(listOf(me), writableUnsigned = listOf(acct), readonlyUnsigned = listOf(usdc, token))
            .ix(Programs.TOKEN, listOf(acct, usdc), byteArrayOf(18) + friend).build()
        assertEquals(Base58.encode(friend), describe(tx).instructions.single().fields.first { it.label == "Owner" }.value)
    }

    @Test fun unlockSessionSignsOnceAndExpires() {
        var now = 1_000L
        val seed = ByteArray(64) { 1 }
        val session = UnlockSession("w", seed, { now }, durationMillis = 180_000)
        assertTrue(session.isActive)
        assertEquals(64, session.consume { it.size })
        assertTrue(seed.all { it == 0.toByte() })
        assertNull(session.consume { it.size })
        assertFalse(session.isActive)

        val expiring = UnlockSession("w", ByteArray(64) { 1 }, { now }, durationMillis = 180_000)
        now += 180_000
        assertFalse(expiring.isActive)
        assertNull(expiring.consume { it.size })
    }
}
