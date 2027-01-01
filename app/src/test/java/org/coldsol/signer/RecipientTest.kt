package org.coldsol.signer

import org.coldsol.signer.crypto.Base58
import org.coldsol.signer.crypto.Bip39
import org.coldsol.signer.solana.Describer
import org.coldsol.signer.solana.KnownAta
import org.coldsol.signer.solana.Message
import org.coldsol.signer.solana.Pda
import org.coldsol.signer.solana.Programs
import org.coldsol.signer.solana.Risk
import org.coldsol.signer.vault.AccountDeriver
import org.coldsol.signer.vault.PathScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipientTest {
    private val accounts = AccountDeriver.derive(Bip39.toSeed(ABANDON, ""), PathScheme.BIP44_CHANGE)
    private val me = accounts[0].publicKey
    private val own = accounts.associate { it.address to "this wallet ${it.label}" }
    private val friend = ByteArray(32).also { Base58.decode("5omQJtDUHA3gMFdHEQg1zZSvcBUVzey5WaKWYRmqF1Vj").copyInto(it) }
    private val usdc = Base58.decode("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
    private val token = Base58.decode(Programs.TOKEN)
    private val ataProg = Base58.decode(Programs.ASSOCIATED_TOKEN)
    private val system = Base58.decode(Programs.SYSTEM)

    private fun ata(owner: ByteArray) = Base58.decode(Pda.associatedTokenAccount(Base58.encode(owner), Base58.encode(usdc), Programs.TOKEN))
    private fun transferChecked(src: ByteArray, dst: ByteArray) = byteArrayOf(12) + TestTx.u64(1_000_000) + byteArrayOf(6)
    private fun describe(bytes: ByteArray) = Describer(own).describe(Message.parse(bytes))

    @Test fun ataMatchesWeb3js() {
        // Values produced by PublicKey.findProgramAddressSync in the interop run.
        assertEquals("8X8ts1CnpZmtqApE2rREA97xEJuSRcomPGVcMFdS2cgY",
            Pda.associatedTokenAccount("Hh8QwFUA6MtVu1qAoq12ucvFHNwCcVTV7hpWjeY1Hztb", "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v", Programs.TOKEN))
        assertEquals("5N3f1tj9v1vc5TUZ8S7mCAnVmjVKrfnzXWhxLaxyZAgt",
            Pda.associatedTokenAccount("HAgk14JpMQLgt6rVgv7cBQFJWFto5Dqxi472uT3DKpqk", "EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v", Programs.TOKEN))
        assertTrue(Pda.isOnCurve(me))
    }

    @Test fun transferToCreatedAtaShowsVerifiedWallet() {
        val dst = ata(friend)
        val tx = TestTx(listOf(me), writableUnsigned = listOf(ata(me), dst), readonlyUnsigned = listOf(friend, usdc, system, token, ataProg))
            .ix(Programs.ASSOCIATED_TOKEN, listOf(me, dst, friend, usdc, system, token), byteArrayOf(1))
            .ix(Programs.TOKEN, listOf(ata(me), usdc, dst, me), transferChecked(ata(me), dst)).build()
        val s = describe(tx)
        val t = s.instructions[1]
        assertEquals(Base58.encode(friend), t.fields.first { it.label == "Recipient wallet ✓" }.value)
        assertNull(t.recipientCheck)
        assertEquals(Risk.INFO, s.worstRisk)
        val h = s.headlines.single()
        assertEquals("1 USDC", h.amount)
        assertEquals(Base58.encode(friend), h.to)
        assertTrue(h.resolved)
    }

    @Test fun decoyAtaCreationIsDanger() {
        val attacker = ByteArray(32) { 0x55 }
        val tx = TestTx(listOf(me), writableUnsigned = listOf(ata(me), ata(friend), attacker), readonlyUnsigned = listOf(friend, usdc, system, token, ataProg))
            .ix(Programs.ASSOCIATED_TOKEN, listOf(me, ata(friend), friend, usdc, system, token), byteArrayOf(1))
            .ix(Programs.TOKEN, listOf(ata(me), usdc, attacker, me), transferChecked(ata(me), attacker)).build()
        val t = describe(tx).instructions[1]
        assertEquals(Risk.DANGER, t.risk)
        assertNotNull(t.recipientCheck)
    }

    @Test fun forgedAtaCreationIsDanger() {
        val fake = ByteArray(32) { 0x66 }
        val tx = TestTx(listOf(me), writableUnsigned = listOf(fake), readonlyUnsigned = listOf(friend, usdc, system, token, ataProg))
            .ix(Programs.ASSOCIATED_TOKEN, listOf(me, fake, friend, usdc, system, token), byteArrayOf(1)).build()
        assertEquals(Risk.DANGER, describe(tx).instructions[0].risk)
    }

    @Test fun transferToOwnAccountIsVerified() {
        val dst = ata(accounts[3].publicKey)
        val tx = TestTx(listOf(me), writableUnsigned = listOf(ata(me), dst), readonlyUnsigned = listOf(usdc, token))
            .ix(Programs.TOKEN, listOf(ata(me), usdc, dst, me), transferChecked(ata(me), dst)).build()
        val t = describe(tx).instructions[0]
        // Classic SPL Token: an address match, not proven ownership (SOL-R1).
        assertTrue(t.fields.first { it.label == "Recipient wallet (address match)" }.value.contains("this wallet Account 4"))
        assertEquals(Risk.INFO, t.risk)
    }

    @Test fun unknownRecipientOffersManualCheck() {
        val dst = ata(friend)
        val tx = TestTx(listOf(me), writableUnsigned = listOf(ata(me), dst), readonlyUnsigned = listOf(usdc, token))
            .ix(Programs.TOKEN, listOf(ata(me), usdc, dst, me), transferChecked(ata(me), dst)).build()
        val t = describe(tx).instructions[0]
        assertEquals(Risk.WARN, t.risk)
        assertTrue(!t.headline!!.resolved && t.headline!!.to.startsWith("token account "))
        val check = t.recipientCheck!!
        // What the review screen does when the user types the friend's wallet address.
        assertEquals(check.destination, Pda.associatedTokenAccount(Base58.encode(friend), check.mint, check.tokenProgram))
    }

    @Test fun addressBookVerifiesKnownRecipient() {
        val dst = ata(friend)
        val tx = TestTx(listOf(me), writableUnsigned = listOf(ata(me), dst), readonlyUnsigned = listOf(usdc, token))
            .ix(Programs.TOKEN, listOf(ata(me), usdc, dst, me), transferChecked(ata(me), dst)).build()
        val entry = KnownAta(Base58.encode(friend), Base58.encode(usdc), Programs.TOKEN)
        val s = Describer(own, mapOf(Base58.encode(dst) to entry)).describe(Message.parse(tx))
        val h = s.headlines.single()
        assertTrue(h.resolved)
        assertEquals(Base58.encode(friend), h.to)
        assertEquals(Risk.INFO, s.worstRisk)

        // A tampered entry claiming the account belongs to someone else must not be trusted.
        val forged = KnownAta(Base58.encode(ByteArray(32) { 0x77 }), Base58.encode(usdc), Programs.TOKEN)
        val t = Describer(own, mapOf(Base58.encode(dst) to forged)).describe(Message.parse(tx))
        assertTrue(!t.headlines.single().resolved)
    }

    @Test fun verifiedCreationsAreReportedForTheAddressBook() {
        val dst = ata(friend)
        val tx = TestTx(listOf(me), writableUnsigned = listOf(ata(me), dst), readonlyUnsigned = listOf(friend, usdc, system, token, ataProg))
            .ix(Programs.ASSOCIATED_TOKEN, listOf(me, dst, friend, usdc, system, token), byteArrayOf(1))
            .ix(Programs.TOKEN, listOf(ata(me), usdc, dst, me), transferChecked(ata(me), dst)).build()
        assertEquals(mapOf(Base58.encode(dst) to KnownAta(Base58.encode(friend), Base58.encode(usdc), Programs.TOKEN)), describe(tx).verifiedAtas)
    }

    @Test fun lookupTableRecipientIsDanger() {
        val b = TestTx(listOf(me), readonlyUnsigned = listOf(system), v0 = true, lookupWritable = 1)
        val tx = b.ixRaw(Programs.SYSTEM, listOf(b.indexOf(me), b.staticCount), TestTx.u32(2) + TestTx.u64(1000)).build()
        val s = describe(tx)
        assertEquals(Risk.DANGER, s.instructions[0].risk)
        assertTrue(s.instructions[0].fields.first { it.label == "To" }.value.startsWith("lookup table"))
    }
}
