package org.coldsol.signer

import co.nstant.`in`.cbor.CborEncoder
import co.nstant.`in`.cbor.model.Array as CborArray
import co.nstant.`in`.cbor.model.ByteString
import co.nstant.`in`.cbor.model.Map as CborMap
import co.nstant.`in`.cbor.model.SimpleValue
import co.nstant.`in`.cbor.model.UnsignedInteger
import org.bouncycastle.math.ec.rfc8032.Ed25519 as Rfc8032
import org.coldsol.signer.crypto.Base58
import org.coldsol.signer.crypto.Bip39
import org.coldsol.signer.crypto.DerivationPath
import org.coldsol.signer.crypto.Fingerprint
import org.coldsol.signer.solana.Describer
import org.coldsol.signer.solana.Message
import org.coldsol.signer.solana.Pda
import org.coldsol.signer.solana.Programs
import org.coldsol.signer.solana.RecipientStatus
import org.coldsol.signer.solana.Risk
import org.coldsol.signer.solana.TxSummary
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
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.util.Random

/** Regression tests for the fourth review (0.5.1). */
class AuditRound4Test {
    private val seed = Bip39.toSeed(ABANDON, "")
    private val fp = Fingerprint.master(seed)
    private val accounts = AccountDeriver.derive(seed, PathScheme.BIP44_CHANGE)
    private val me = accounts[0].publicKey
    private val own = accounts.associate { it.address to "this wallet ${it.label}" }
    private val attacker = Base58.decode("5omQJtDUHA3gMFdHEQg1zZSvcBUVzey5WaKWYRmqF1Vj")
    private val friend = ByteArray(32) { 9 }
    private val usdc = Base58.decode("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
    private val stakeProg = Base58.decode(Programs.STAKE)
    private val system = Base58.decode(Programs.SYSTEM)
    private val token = Base58.decode(Programs.TOKEN)
    private val myStake = ByteArray(32) { 3 }

    private fun describe(tx: ByteArray) = Describer(own).describe(Message.parse(tx))
    private fun ata(owner: ByteArray) = Base58.decode(Pda.associatedTokenAccount(Base58.encode(owner), Base58.encode(usdc), Programs.TOKEN))

    /** Same filter as SignScreens.RiskLines: the lines the compact review shows. */
    private fun riskLines(s: TxSummary) = s.instructions.filter { it.risk != Risk.INFO && !(it.recipientCheck != null && it.headline?.alert == null) }

    // 1. Attacker's stake account S names us as staker (plain Initialize needs nobody's signature). Funding a
    // "split destination" of S with more than the rent reserve hands the deposit to S's withdrawer.
    @Test fun overfundedSplitDestinationIsRed() {
        val s = ByteArray(32) { 4 }
        val x = ByteArray(32) { 5 }
        val viaCreate = TestTx(listOf(me, x), writableUnsigned = listOf(s), readonlyUnsigned = listOf(system, stakeProg))
            .ix(Programs.SYSTEM, listOf(me, x), TestTx.u32(0) + TestTx.u64(100_000_000_000) + TestTx.u64(200) + stakeProg)
            .ix(Programs.STAKE, listOf(s, x, me), TestTx.u32(3) + TestTx.u64(1_000_000))
            .build()
        val sum = describe(viaCreate)
        assertEquals(Risk.DANGER, sum.worstRisk)
        assertEquals(RecipientStatus.UNKNOWN, sum.headlines.single().status)
        assertTrue(sum.needsAcknowledgement(emptySet()))

        // Same through a plain transfer into the destination (web3.js splitWithSeed funds it this way).
        val viaTransfer = TestTx(listOf(me), writableUnsigned = listOf(s, x), readonlyUnsigned = listOf(system, stakeProg))
            .ix(Programs.SYSTEM, listOf(me, x), TestTx.u32(2) + TestTx.u64(100_000_000_000))
            .ix(Programs.STAKE, listOf(s, x, me), TestTx.u32(3) + TestTx.u64(1_000_000))
            .build()
        assertEquals(Risk.DANGER, describe(viaTransfer).worstRisk)

        // The rent reserve web3.js actually deposits stays a normal split (see StakeTest "split").
        val normal = TestTx(listOf(me, x), writableUnsigned = listOf(s), readonlyUnsigned = listOf(system, stakeProg))
            .ix(Programs.SYSTEM, listOf(me, x), TestTx.u32(0) + TestTx.u64(2_282_880) + TestTx.u64(200) + stakeProg)
            .ix(Programs.STAKE, listOf(s, x, me), TestTx.u32(3) + TestTx.u64(1_000_000))
            .build()
        assertEquals(Risk.INFO, describe(normal).worstRisk)
    }

    /** 2026-12-06 audit SOL-M3: many deposits, each under the limit, are summed per split destination. */
    @Test fun splitFundingIsSummedPerDestination() {
        val s = ByteArray(32) { 4 }
        val x = ByteArray(32) { 5 }
        var tx = TestTx(listOf(me), writableUnsigned = listOf(s, x), readonlyUnsigned = listOf(system, stakeProg))
        repeat(5) { tx = tx.ix(Programs.SYSTEM, listOf(me, x), TestTx.u32(2) + TestTx.u64(2_000_000)) }
        val sum = describe(tx.ix(Programs.STAKE, listOf(s, x, me), TestTx.u32(3) + TestTx.u64(1_000_000)).build())
        assertEquals(Risk.DANGER, sum.worstRisk)
        assertTrue(sum.needsAcknowledgement(emptySet()))
    }

    private fun lockupArgs(ts: Long?, epoch: Long?, custodian: ByteArray?): ByteArray =
        (ts?.let { byteArrayOf(1) + TestTx.u64(it) } ?: byteArrayOf(0)) +
            (epoch?.let { byteArrayOf(1) + TestTx.u64(it) } ?: byteArrayOf(0)) +
            (custodian?.let { byteArrayOf(1) + it } ?: byteArrayOf(0))

    private fun setLockup(args: ByteArray) = describe(
        TestTx(listOf(me), writableUnsigned = listOf(myStake), readonlyUnsigned = listOf(stakeProg))
            .ix(Programs.STAKE, listOf(myStake, me), TestTx.u32(6) + args).build(),
    ).instructions.single()

    // 2. SetLockup can freeze an existing stake account until a stranger releases it.
    @Test fun setLockupIsParsedAndRedUnlessOurCustodian() {
        val ransom = setLockup(lockupArgs(253402300799L, null, attacker))
        assertEquals(Risk.DANGER, ransom.risk)
        assertTrue(ransom.fields.any { it.value == "9999-12-31 (UTC)" })
        assertTrue(ransom.fields.any { it.value == Base58.encode(attacker) })
        // The summary heads this as "Freezes assets" instead of "No assets leave".
        assertTrue(ransom.freezes)
        assertFalse(setLockup(lockupArgs(0, 0, null)).freezes)

        // Extending the lockup without naming our custodian: the current one is not visible offline.
        assertEquals(Risk.DANGER, setLockup(lockupArgs(253402300799L, null, null)).risk)
        assertEquals(Risk.DANGER, setLockup(lockupArgs(null, null, attacker)).risk)
        // Our own custodian, or clearing the lockup, is only a notice.
        assertEquals(Risk.WARN, setLockup(lockupArgs(253402300799L, null, me)).risk)
        assertEquals(Risk.WARN, setLockup(lockupArgs(0, 0, null)).risk)
        // Bad option tag: the instruction alone is marked as malformed.
        assertEquals("Malformed instruction", setLockup(byteArrayOf(2)).title)

        // SetLockupChecked: new custodian as account #2.
        val checked = describe(
            TestTx(listOf(me, attacker), writableUnsigned = listOf(myStake), readonlyUnsigned = listOf(stakeProg))
                .ix(Programs.STAKE, listOf(myStake, me, attacker), TestTx.u32(12) + byteArrayOf(1) + TestTx.u64(253402300799L) + byteArrayOf(0)).build(),
        ).instructions.single()
        assertEquals(Risk.DANGER, checked.risk)
    }

    // 3. A burn bundled with an ordinary transfer used to be yellow and absent from the compact screen.
    @Test fun burnIsRedAndShownAsOutflow() {
        val tx = TestTx(listOf(me), writableUnsigned = listOf(friend, ata(me), usdc), readonlyUnsigned = listOf(system, token))
            .ix(Programs.SYSTEM, listOf(me, friend), TestTx.u32(2) + TestTx.u64(10_000_000))
            .ix(Programs.TOKEN, listOf(ata(me), usdc, me), byteArrayOf(15) + TestTx.u64(5_000_000_000_000) + byteArrayOf(6))
            .build()
        val s = describe(tx)
        assertEquals(Risk.DANGER, s.worstRisk)
        assertTrue(s.needsAcknowledgement(emptySet()))
        assertEquals("5000000 USDC", s.headlines[1].amount)
        assertNotNull(s.headlines[1].alert)
        assertEquals(1, riskLines(s).size)
    }

    // 4. Every yellow instruction reaches the compact screen, even without a note.
    @Test fun everyNonGreenInstructionIsListed() {
        val other = ByteArray(32) { 8 }
        val tx = TestTx(listOf(me), writableUnsigned = listOf(friend, other), readonlyUnsigned = listOf(system))
            .ix(Programs.SYSTEM, listOf(me, friend), TestTx.u32(2) + TestTx.u64(10_000_000))
            .ix(Programs.SYSTEM, listOf(other), TestTx.u32(8) + TestTx.u64(100))
            .build()
        val s = describe(tx)
        assertEquals(Risk.WARN, s.instructions[1].risk)
        assertEquals(listOf(s.instructions[1]), riskLines(s))
        assertTrue(s.instructions.filter { it.risk != Risk.INFO }.all { it.note != null })
    }

    // 5. Handing a nonce account to a stranger lets them take its SOL.
    @Test fun authorizeNonceToStrangerIsRed() {
        val nonce = ByteArray(32) { 6 }
        fun authorize(to: ByteArray) = describe(
            TestTx(listOf(me), writableUnsigned = listOf(nonce), readonlyUnsigned = listOf(system))
                .ix(Programs.SYSTEM, listOf(nonce, me), TestTx.u32(7) + to).build(),
        )
        assertEquals(Risk.DANGER, authorize(attacker).worstRisk)
        assertEquals(Risk.INFO, authorize(accounts[1].publicKey).worstRisk)
    }

    private fun request(xfp: BigInteger, address: ByteArray? = null): ByteArray {
        val comps = CborArray()
        listOf(44, 501, 0, 0).forEach { comps.add(UnsignedInteger(it.toLong())); comps.add(SimpleValue.TRUE) }
        val keypath = CborMap().put(UnsignedInteger(1), comps).put(UnsignedInteger(2), UnsignedInteger(xfp))
        val map = CborMap().put(UnsignedInteger(2), ByteString(byteArrayOf(1))).put(UnsignedInteger(3), keypath).put(UnsignedInteger(6), UnsignedInteger(1))
        if (address != null) map.put(UnsignedInteger(4), ByteString(address))
        return ByteArrayOutputStream().also { CborEncoder(it).encode(map) }.toByteArray()
    }

    // 6. A fingerprint wider than 32 bits was truncated to its low bits instead of rejected.
    @Test fun oversizedFingerprintIsRejected() {
        val real = BigInteger(1, fp)
        assertTrue(KeystoneUr.decodeSignRequest(request(real)).sourceFingerprint!!.contentEquals(fp))
        try {
            KeystoneUr.decodeSignRequest(request(real.add(BigInteger.ONE.shiftLeft(32))))
            throw AssertionError("expected rejection")
        } catch (_: IllegalArgumentException) {}
    }

    // 7. A request address that is not a 32-byte key was silently ignored.
    @Test fun requestAddressMustMatchInEveryEncoding() {
        val tx = TestTx(listOf(me), writableUnsigned = listOf(friend), readonlyUnsigned = listOf(system))
            .ix(Programs.SYSTEM, listOf(me, friend), TestTx.u32(2) + TestTx.u64(1)).build()
        fun review(address: ByteArray?) = SignLogic.review(
            KeystoneUr.SignRequest(null, tx, DerivationPath(listOf(44, 501, 0, 0)), fp, address, null, 1), fp, accounts,
        )
        assertTrue(review(null) is Review.Transaction)
        assertTrue(review(me) is Review.Transaction)
        assertTrue(review(accounts[0].address.toByteArray()) is Review.Transaction)
        for (bad in listOf(attacker, Base58.encode(attacker).toByteArray(), ByteArray(20))) {
            try { review(bad); throw AssertionError("expected rejection") } catch (_: RejectedException) {}
        }
    }

    // 8. The on-curve rule matches Solana: small-order points are on the curve (BouncyCastle says they are not).
    @Test fun onCurveMatchesSolana() {
        val identity = ByteArray(32).also { it[0] = 1 }
        assertTrue(Pda.isOnCurve(identity))
        assertFalse(Rfc8032.validatePublicKeyPartial(identity, 0))
        assertTrue(Pda.isOnCurve(ByteArray(32))) // y = 0, a point of order 4
        // Ordinary encodings: agrees with BouncyCastle.
        val rnd = Random(1)
        repeat(2000) {
            val k = ByteArray(32).also(rnd::nextBytes)
            assertEquals(Rfc8032.validatePublicKeyPartial(k, 0), Pda.isOnCurve(k))
        }
        accounts.forEach { assertTrue(Pda.isOnCurve(it.publicKey)) }
    }
}
