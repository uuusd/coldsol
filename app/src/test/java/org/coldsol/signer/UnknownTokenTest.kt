package org.coldsol.signer

import org.coldsol.signer.crypto.Base58
import org.coldsol.signer.crypto.Bip39
import org.coldsol.signer.solana.Describer
import org.coldsol.signer.solana.Message
import org.coldsol.signer.solana.Pda
import org.coldsol.signer.solana.Programs
import org.coldsol.signer.solana.RecipientStatus
import org.coldsol.signer.solana.Risk
import org.coldsol.signer.solana.TxSummary
import org.coldsol.signer.ui.SeenRange
import org.coldsol.signer.vault.AccountDeriver
import org.coldsol.signer.vault.PathScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The payment summary must say which token leaves, also when it has no built-in name. */
class UnknownTokenTest {
    private val accounts = AccountDeriver.derive(Bip39.toSeed(ABANDON, ""), PathScheme.BIP44_CHANGE)
    private val me = accounts[0].publicKey
    private val friend = Base58.decode("5omQJtDUHA3gMFdHEQg1zZSvcBUVzey5WaKWYRmqF1Vj")
    private val usdc = Base58.decode("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
    private val mintA = ByteArray(32) { 0x21 }
    private val mintB = ByteArray(32) { 0x22 }
    private val token = Base58.decode(Programs.TOKEN)
    private val ataProg = Base58.decode(Programs.ASSOCIATED_TOKEN)
    private val system = Base58.decode(Programs.SYSTEM)

    private fun ata(owner: ByteArray, mint: ByteArray) = Base58.decode(Pda.associatedTokenAccount(Base58.encode(owner), Base58.encode(mint), Programs.TOKEN))

    private fun send(mint: ByteArray, owner: ByteArray, create: Boolean, history: Map<String, Int> = emptyMap()): TxSummary {
        val src = ata(me, mint); val dst = ata(owner, mint)
        val tx = TestTx(listOf(me), writableUnsigned = listOf(src, dst), readonlyUnsigned = listOf(owner, mint, system, token, ataProg))
        if (create) tx.ix(Programs.ASSOCIATED_TOKEN, listOf(me, dst, owner, mint, system, token), byteArrayOf(1))
        tx.ix(Programs.TOKEN, listOf(src, mint, dst, me), byteArrayOf(12) + TestTx.u64(1_500_000) + byteArrayOf(6))
        return Describer(accounts.associate { it.address to it.label }, history = history).describe(Message.parse(tx.build()))
    }

    @Test fun aStrangerPaidInAnUnknownTokenIsNotAPlainNumber() {
        val s = send(mintA, friend, create = true)
        val h = s.headlines.single()
        assertEquals(RecipientStatus.PROVEN, h.status) // was green, with the mint only in the collapsed details
        assertEquals(Base58.encode(mintA), h.unknownToken)
        assertEquals(Risk.WARN, s.worstRisk)
        assertTrue(s.warnings.single().second.contains(Base58.encode(mintA)))
        assertFalse(s.needsAcknowledgement(emptySet()))
    }

    @Test fun twoUnknownTokensAreToldApart() {
        for (create in listOf(true, false)) {
            val a = send(mintA, accounts[3].publicKey, create); val b = send(mintB, accounts[3].publicKey, create)
            assertEquals(a.headlines.single().amount, b.headlines.single().amount)
            assertEquals(Base58.encode(mintA), a.headlines.single().unknownToken)
            assertEquals(Base58.encode(mintB), b.headlines.single().unknownToken)
        }
    }

    @Test fun theTokenSurvivesTheLookAlikeCheck() {
        val twin = Base58.encode(friend).let { it.take(5) + "1".repeat(it.length - 10) + it.takeLast(5) }
        val h = send(mintA, friend, create = true, history = mapOf(twin to 1)).headlines.single()
        assertTrue(h.alert!!.contains("poisoning"))
        assertEquals(Base58.encode(mintA), h.unknownToken)
    }

    @Test fun listedTokensStayPlain() {
        val s = send(usdc, friend, create = true)
        assertNull(s.headlines.single().unknownToken)
        assertEquals("1.5 USDC", s.headlines.single().amount)
        assertEquals(Risk.INFO, s.worstRisk)
    }

    @Test fun aLongMessageMustBeScrolledThroughWithoutAGap() {
        val r = SeenRange()
        assertFalse(r.show(0f, 400f, 1000f))
        assertFalse(r.show(600f, 1000f, 1000f)) // jumped to the end: the middle is missing
        assertEquals(400f, r.upTo)
        assertFalse(r.show(300f, 700f, 1000f))
        assertTrue(r.show(600f, 1000f, 1000f))
        assertFalse(r.show(0f, 400f, 1200f)) // laid out anew
        assertFalse(SeenRange().show(0f, 0f, 50f)) // off screen
        assertTrue(SeenRange().show(0f, 50f, 50f))
    }
}
