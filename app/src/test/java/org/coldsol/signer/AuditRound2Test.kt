package org.coldsol.signer

import co.nstant.`in`.cbor.CborEncoder
import co.nstant.`in`.cbor.model.Array as CborArray
import co.nstant.`in`.cbor.model.ByteString
import co.nstant.`in`.cbor.model.Map as CborMap
import co.nstant.`in`.cbor.model.SimpleValue
import co.nstant.`in`.cbor.model.UnsignedInteger
import org.coldsol.signer.crypto.Base58
import org.coldsol.signer.crypto.Bip39
import org.coldsol.signer.solana.Describer
import org.coldsol.signer.solana.Message
import org.coldsol.signer.solana.Pda
import org.coldsol.signer.solana.Programs
import org.coldsol.signer.solana.Risk
import org.coldsol.signer.ur.KeystoneUr
import org.coldsol.signer.vault.AccountDeriver
import org.coldsol.signer.vault.PathScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.math.BigInteger

/** Regression tests for the second security review (0.3.1). */
class AuditRound2Test {
    private val accounts = AccountDeriver.derive(Bip39.toSeed(ABANDON, ""), PathScheme.BIP44_CHANGE)
    private val me = accounts[0].publicKey
    private val own = accounts.associate { it.address to "this wallet ${it.label}" }
    private val other = ByteArray(32) { 0x31 }
    private val system = Base58.decode(Programs.SYSTEM)
    private val token = Base58.decode(Programs.TOKEN)
    private val ataProg = Base58.decode(Programs.ASSOCIATED_TOKEN)
    private val usdc = Base58.decode("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
    private val friend = Base58.decode("5omQJtDUHA3gMFdHEQg1zZSvcBUVzey5WaKWYRmqF1Vj")

    private fun describe(tx: ByteArray) = Describer(own).describe(Message.parse(tx))
    private fun ata(owner: ByteArray) = Base58.decode(Pda.associatedTokenAccount(Base58.encode(owner), Base58.encode(usdc), Programs.TOKEN))

    // Allocate on a funded wallet account freezes its SOL for good: System transfers and fees need an empty data field.
    @Test fun allocateOnOwnAccountIsDanger() {
        val ownTx = TestTx(listOf(me), readonlyUnsigned = listOf(system))
            .ix(Programs.SYSTEM, listOf(me), TestTx.u32(8) + TestTx.u64(100)).build()
        assertEquals(Risk.DANGER, describe(ownTx).worstRisk)
        val otherTx = TestTx(listOf(me, other), readonlyUnsigned = listOf(system))
            .ix(Programs.SYSTEM, listOf(other), TestTx.u32(8) + TestTx.u64(100)).build()
        assertEquals(Risk.WARN, describe(otherTx).worstRisk)
    }

    // Closing a wSOL account sends its whole SOL balance, not just rent, to the destination.
    @Test fun closeAccountToStrangerIsATransfer() {
        val toStranger = TestTx(listOf(me), writableUnsigned = listOf(ata(me), other), readonlyUnsigned = listOf(token))
            .ix(Programs.TOKEN, listOf(ata(me), other, me), byteArrayOf(9)).build()
        val s = describe(toStranger)
        assertEquals(Risk.DANGER, s.worstRisk)
        assertTrue(s.headlines.single().alert != null)

        val toSelf = TestTx(listOf(me), writableUnsigned = listOf(ata(me)), readonlyUnsigned = listOf(token))
            .ix(Programs.TOKEN, listOf(ata(me), me, me), byteArrayOf(9)).build()
        assertEquals(Risk.INFO, describe(toSelf).worstRisk)
    }

    // A nonce account whose authority is someone else can be emptied by them.
    @Test fun nonceWithForeignAuthorityIsWarned() {
        val nonce = ByteArray(32) { 0x41 }
        val sysvars = listOf(Base58.decode("SysvarRecentB1ockHashes11111111111111111111"), Base58.decode("SysvarRent111111111111111111111111111111111"))
        fun init(authority: ByteArray) = TestTx(listOf(me), writableUnsigned = listOf(nonce), readonlyUnsigned = sysvars + system)
            .ix(Programs.SYSTEM, listOf(nonce) + sysvars, TestTx.u32(6) + authority).build()
        assertEquals(Risk.WARN, describe(init(other)).worstRisk)
        assertEquals(Risk.INFO, describe(init(me)).worstRisk)
    }

    // Only token accounts the transaction pays are remembered: a bundled, unrelated ATA creation must not be.
    @Test fun addressBookOnlyLearnsActualRecipients() {
        val createOnly = TestTx(listOf(me), writableUnsigned = listOf(ata(friend)), readonlyUnsigned = listOf(friend, usdc, system, token, ataProg))
            .ix(Programs.ASSOCIATED_TOKEN, listOf(me, ata(friend), friend, usdc, system, token), byteArrayOf(1)).build()
        assertEquals(emptyMap<String, Any>(), describe(createOnly).verifiedAtas)

        val pay = TestTx(listOf(me), writableUnsigned = listOf(ata(me), ata(friend)), readonlyUnsigned = listOf(friend, usdc, system, token, ataProg))
            .ix(Programs.ASSOCIATED_TOKEN, listOf(me, ata(friend), friend, usdc, system, token), byteArrayOf(1))
            .ix(Programs.TOKEN, listOf(ata(me), usdc, ata(friend), me), byteArrayOf(12) + TestTx.u64(1) + byteArrayOf(6)).build()
        assertEquals(setOf(Base58.encode(ata(friend))), describe(pay).verifiedAtas.keys)
    }

    // RecoverNested (and future ATA instructions) are not creations and must not be labelled as such.
    @Test fun nonCreateAtaInstructionIsUnparsed() {
        val tx = TestTx(listOf(me), writableUnsigned = listOf(other), readonlyUnsigned = listOf(ataProg))
            .ix(Programs.ASSOCIATED_TOKEN, listOf(other, me), byteArrayOf(2)).build()
        val view = describe(tx).instructions.single()
        assertEquals("Unknown program call", view.title)
        assertEquals(Risk.DANGER, view.risk)
    }

    // A path index of 2^32 + 44 used to be truncated to 44 by BigInteger.toInt().
    @Test fun oversizedPathIndexIsRejected() {
        val comps = CborArray()
        listOf(BigInteger.TWO.pow(32).add(BigInteger.valueOf(44)), BigInteger.valueOf(501), BigInteger.ZERO, BigInteger.ZERO)
            .forEach { comps.add(UnsignedInteger(it)); comps.add(SimpleValue.TRUE) }
        val keypath = CborMap().put(UnsignedInteger(1), comps)
        val map = CborMap()
            .put(UnsignedInteger(2), ByteString(byteArrayOf(1)))
            .put(UnsignedInteger(3), keypath)
            .put(UnsignedInteger(6), UnsignedInteger(1))
        val cbor = ByteArrayOutputStream().also { CborEncoder(it).encode(map) }.toByteArray()
        try { KeystoneUr.decodeSignRequest(cbor); fail("must reject") } catch (_: IllegalArgumentException) {}
    }
}
