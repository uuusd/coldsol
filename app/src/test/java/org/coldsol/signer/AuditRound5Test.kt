package org.coldsol.signer

import org.coldsol.signer.crypto.Base58
import org.coldsol.signer.crypto.Bip39
import org.coldsol.signer.solana.Describer
import org.coldsol.signer.solana.Message
import org.coldsol.signer.solana.Programs
import org.coldsol.signer.solana.RecipientStatus
import org.coldsol.signer.solana.Risk
import org.coldsol.signer.vault.AccountDeriver
import org.coldsol.signer.vault.PathScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression tests for 0.5.4: recipient history and address-poisoning detection. */
class AuditRound5Test {
    private val seed = Bip39.toSeed(ABANDON, "")
    private val accounts = AccountDeriver.derive(seed, PathScheme.BIP44_CHANGE)
    private val me = accounts[0].publicKey
    private val own = accounts.associate { it.address to "this wallet ${it.label}" }
    private val friend = ByteArray(32) { 9 }
    private val friendAddr = Base58.encode(friend)
    private val system = Base58.decode(Programs.SYSTEM)

    /** Same first and last three characters as [a], different middle. */
    private fun mimicOf(a: String) = a.take(3) + (if (a[3] == '2') "3" else "2").repeat(a.length - 6) + a.takeLast(3)

    private fun pay(to: ByteArray, lamports: Long = 1_000_000_000) =
        Message.parse(TestTx(listOf(me), writableUnsigned = listOf(to), readonlyUnsigned = listOf(system))
            .ix(Programs.SYSTEM, listOf(me, to), TestTx.u32(2) + TestTx.u64(lamports)).build())

    @Test fun lookAlikeOfPreviousRecipientIsRedAndNeedsAck() {
        val s = Describer(own, history = mapOf(mimicOf(friendAddr) to 3)).describe(pay(friend))
        val h = s.headlines.single()
        assertNotNull(h.alert)
        assertEquals(Risk.DANGER, s.worstRisk)
        assertTrue(s.needsAcknowledgement(emptySet()))
        assertEquals(listOf(friendAddr), s.recipients)
    }

    @Test fun lookAlikeOfOwnAccountIsRed() {
        val s = Describer(own + (mimicOf(friendAddr) to "Wallet 2 Account 1")).describe(pay(friend))
        assertTrue(s.headlines.single().alert!!.contains("account on this device"))
        assertTrue(s.needsAcknowledgement(emptySet()))
    }

    @Test fun knownAndNewRecipientsStayQuiet() {
        val known = Describer(own, history = mapOf(friendAddr to 2)).describe(pay(friend))
        assertEquals(2, known.headlines.single().timesBefore)
        assertNull(known.headlines.single().alert)
        assertEquals(Risk.INFO, known.worstRisk)
        val fresh = Describer(own).describe(pay(friend))
        assertEquals(0, fresh.headlines.single().timesBefore)
        assertEquals(Risk.INFO, fresh.worstRisk)
        // A known recipient is never a look-alike of itself, even with other similar entries around.
        val both = Describer(own, history = mapOf(friendAddr to 1, mimicOf(friendAddr) to 1)).describe(pay(friend))
        assertNull(both.headlines.single().alert)
    }

    @Test fun ownAccountsAreNotRemembered() {
        val s = Describer(own).describe(pay(accounts[1].publicKey))
        assertEquals(RecipientStatus.SELF, s.headlines.single().status)
        assertTrue(s.recipients.isEmpty())
    }
}
