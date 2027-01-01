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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression tests for the 2026-12-06 audit (SOL-H1 ATA owner changes, SOL-H2 unknown asset effects). */
class Audit6Test {
    private val seed = Bip39.toSeed(ABANDON, "")
    private val accounts = AccountDeriver.derive(seed, PathScheme.BIP44_CHANGE)
    private val me = accounts[0].publicKey
    private val own = accounts.associate { it.address to "this wallet ${it.label}" }
    private val tokenAccount = ByteArray(32) { 3 }
    private val delegate = ByteArray(32) { 9 }
    private val friend = ByteArray(32) { 5 }
    private val token = Base58.decode(Programs.TOKEN)
    private val system = Base58.decode(Programs.SYSTEM)
    private val unknownProgram = ByteArray(32) { 0x42 }

    private fun describe(tx: TestTx) = Describer(own).describe(Message.parse(tx.build()))

    @Test fun approveIsUnexplained() {
        val s = describe(TestTx(listOf(me), writableUnsigned = listOf(tokenAccount), readonlyUnsigned = listOf(delegate, token))
            .ix(Programs.TOKEN, listOf(tokenAccount, delegate, me), byteArrayOf(4) + TestTx.u64(1_000_000)))
        assertTrue(s.headlines.isEmpty())
        assertEquals(1, s.unexplained.size)
    }

    @Test fun setAuthorityIsUnexplained() {
        val s = describe(TestTx(listOf(me), writableUnsigned = listOf(tokenAccount), readonlyUnsigned = listOf(token))
            .ix(Programs.TOKEN, listOf(tokenAccount, me), byteArrayOf(6, 2, 1) + delegate))
        assertEquals(1, s.unexplained.size)
    }

    @Test fun unknownProgramIsUnexplained() {
        val s = describe(TestTx(listOf(me), readonlyUnsigned = listOf(unknownProgram))
            .ix(Base58.encode(unknownProgram), listOf(me), byteArrayOf(1, 2, 3)))
        assertEquals(1, s.unexplained.size)
    }

    /** A payment next to an unknown call: the payment is shown and the unknown call is still listed. */
    @Test fun paymentPlusUnknownProgramKeepsBoth() {
        val s = describe(TestTx(listOf(me), writableUnsigned = listOf(friend), readonlyUnsigned = listOf(system, unknownProgram))
            .ix(Programs.SYSTEM, listOf(me, friend), TestTx.u32(2) + TestTx.u64(1_000_000_000))
            .ix(Base58.encode(unknownProgram), listOf(me), byteArrayOf(1)))
        assertEquals(1, s.headlines.size)
        assertEquals(1, s.unexplained.size)
    }

    /** A plain payment and a revoke have no unexplained effects. */
    @Test fun ordinaryTransactionsStayClean() {
        val pay = describe(TestTx(listOf(me), writableUnsigned = listOf(friend), readonlyUnsigned = listOf(system))
            .ix(Programs.SYSTEM, listOf(me, friend), TestTx.u32(2) + TestTx.u64(1_000_000_000)))
        assertTrue(pay.unexplained.isEmpty())
        val revoke = describe(TestTx(listOf(me), writableUnsigned = listOf(tokenAccount), readonlyUnsigned = listOf(token))
            .ix(Programs.TOKEN, listOf(tokenAccount, me), byteArrayOf(5)))
        assertTrue(revoke.unexplained.isEmpty())
    }

    private val usdc = Base58.decode("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
    private val friendWallet = Base58.decode("5omQJtDUHA3gMFdHEQg1zZSvcBUVzey5WaKWYRmqF1Vj")
    private val ataProg = Base58.decode(Programs.ASSOCIATED_TOKEN)
    private fun ata(owner: ByteArray) = Base58.decode(Pda.associatedTokenAccount(Base58.encode(owner), Base58.encode(usdc), Programs.TOKEN))
    private val transferChecked = byteArrayOf(12) + TestTx.u64(1_000_000) + byteArrayOf(6)
    private val setOwnerToDelegate = byteArrayOf(6, 2, 1) + delegate

    /** Baseline: paying an own ATA is SELF. */
    @Test fun ownAtaPaymentIsSelf() {
        val s = describe(TestTx(listOf(me), writableUnsigned = listOf(ata(me), ata(friendWallet)), readonlyUnsigned = listOf(usdc, token))
            .ix(Programs.TOKEN, listOf(ata(friendWallet), usdc, ata(me), me), transferChecked))
        assertEquals(RecipientStatus.SELF, s.headlines.single().status)
    }

    /** SOL-H1: an ATA whose owner is changed in the same transaction is not a verified recipient. */
    @Test fun ownerChangedInSameTxIsUnverified() {
        val s = describe(TestTx(listOf(me), writableUnsigned = listOf(ata(me), ata(friendWallet)), readonlyUnsigned = listOf(usdc, token))
            .ix(Programs.TOKEN, listOf(ata(friendWallet), usdc, ata(me), me), transferChecked)
            .ix(Programs.TOKEN, listOf(ata(me), me), setOwnerToDelegate))
        assertEquals(RecipientStatus.UNKNOWN, s.headlines.single().status)
        assertEquals(Risk.DANGER, s.worstRisk)
    }

    /** SOL-H1: an ATA created in this transaction but reassigned too is not remembered as verified. */
    @Test fun reassignedCreatedAtaNotRemembered() {
        val s = describe(TestTx(listOf(me), writableUnsigned = listOf(ata(me), ata(friendWallet)), readonlyUnsigned = listOf(friendWallet, usdc, system, token, ataProg))
            .ix(Programs.ASSOCIATED_TOKEN, listOf(me, ata(friendWallet), friendWallet, usdc, system, token), byteArrayOf(1))
            .ix(Programs.TOKEN, listOf(ata(me), usdc, ata(friendWallet), me), transferChecked)
            .ix(Programs.TOKEN, listOf(ata(friendWallet), me), setOwnerToDelegate))
        assertEquals(RecipientStatus.UNKNOWN, s.headlines.single().status)
        assertTrue(s.verifiedAtas.isEmpty())
    }

    /** SOL-M4: signatures verified by a precompile are charged like transaction signatures. */
    @Test fun precompileSignaturesCountInFee() {
        val ed = Base58.decode("Ed25519SigVerify111111111111111111111111111")
        val base = describe(TestTx(listOf(me), writableUnsigned = listOf(friend), readonlyUnsigned = listOf(system))
            .ix(Programs.SYSTEM, listOf(me, friend), TestTx.u32(2) + TestTx.u64(1)))
        val with = describe(TestTx(listOf(me), writableUnsigned = listOf(friend), readonlyUnsigned = listOf(system, ed))
            .ix(Programs.SYSTEM, listOf(me, friend), TestTx.u32(2) + TestTx.u64(1))
            .ix(Base58.encode(ed), emptyList(), byteArrayOf(3, 0) + ByteArray(14)))
        // No priority fee: the difference is exactly the three precompile signatures.
        assertEquals(15_000L, with.estimatedMaxFeeLamports.toLong() - base.estimatedMaxFeeLamports.toLong())
    }

    /** SOL-M4: a Token-2022 transfer warns that fees and hooks are not visible offline. */
    @Test fun token2022TransferWarns() {
        val t22 = Base58.decode(Programs.TOKEN_2022)
        val s = describe(TestTx(listOf(me), writableUnsigned = listOf(tokenAccount, friend), readonlyUnsigned = listOf(usdc, t22))
            .ix(Programs.TOKEN_2022, listOf(tokenAccount, usdc, friend, me), transferChecked))
        assertTrue(s.warnings.any { it.second.contains("Token-2022") })
    }

    /** SOL-L1: a compact-u16 third byte above 0x03 and oversized transactions are rejected. */
    @Test fun messageBoundsAreChecked() {
        val ok = TestTx(listOf(me), writableUnsigned = listOf(friend), readonlyUnsigned = listOf(system))
            .ix(Programs.SYSTEM, listOf(me, friend), TestTx.u32(2) + TestTx.u64(1)).build()
        Message.parse(ok)
        val big = TestTx(listOf(me), readonlyUnsigned = listOf(unknownProgram))
            .ix(Base58.encode(unknownProgram), listOf(me), ByteArray(1200)).build()
        try { Message.parse(big); org.junit.Assert.fail("oversized accepted") } catch (_: IllegalArgumentException) {}
        // Header, then an account count encoded as 0x80 0x80 0x04 (bit 16 set).
        val bad = byteArrayOf(1, 0, 0, 0x80.toByte(), 0x80.toByte(), 0x04)
        try { Message.parse(bad); org.junit.Assert.fail("wide compact-u16 accepted") } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("16"))
        }
    }

    private fun ata22(owner: ByteArray) = Base58.decode(Pda.associatedTokenAccount(Base58.encode(owner), Base58.encode(usdc), Programs.TOKEN_2022))

    /** SOL-R1: a classic SPL ATA match never claims the current owner; the status is flagged. */
    @Test fun classicAtaMatchIsFlagged() {
        val self = describe(TestTx(listOf(me), writableUnsigned = listOf(ata(me), ata(friendWallet)), readonlyUnsigned = listOf(usdc, token))
            .ix(Programs.TOKEN, listOf(ata(friendWallet), usdc, ata(me), me), transferChecked)).headlines.single()
        assertEquals(RecipientStatus.SELF, self.status)
        assertTrue(self.ownerMayChange)
    }

    /** SOL-R1: Token-2022 ATAs have an immutable owner. */
    @Test fun token2022AtaIsProven() {
        val t22 = Base58.decode(Programs.TOKEN_2022)
        val h = describe(TestTx(listOf(me), writableUnsigned = listOf(ata22(me), tokenAccount), readonlyUnsigned = listOf(usdc, t22))
            .ix(Programs.TOKEN_2022, listOf(tokenAccount, usdc, ata22(me), me), transferChecked)).headlines.single()
        assertEquals(RecipientStatus.SELF, h.status)
        assertTrue(!h.ownerMayChange)
    }

    /** SOL-R1: an ATA created before the transfer is proven; created after, it proves nothing. */
    @Test fun createOrderMatters() {
        fun tx(createFirst: Boolean): org.coldsol.signer.solana.TxSummary {
            var t = TestTx(listOf(me), writableUnsigned = listOf(ata(me), ata(friendWallet)), readonlyUnsigned = listOf(friendWallet, usdc, system, token, ataProg))
            val create = { x: TestTx -> x.ix(Programs.ASSOCIATED_TOKEN, listOf(me, ata(friendWallet), friendWallet, usdc, system, token), byteArrayOf(1)) }
            val pay = { x: TestTx -> x.ix(Programs.TOKEN, listOf(ata(me), usdc, ata(friendWallet), me), transferChecked) }
            t = if (createFirst) pay(create(t)) else create(pay(t))
            return describe(t)
        }
        val first = tx(true).headlines.single()
        assertEquals(RecipientStatus.PROVEN, first.status)
        assertTrue(!first.ownerMayChange)
        val after = tx(false).headlines.single()
        assertEquals(RecipientStatus.UNKNOWN, after.status)
    }

    /** SOL-R1 (round 3): an unknown program between the ATA check and the transfer may change the account via CPI. */
    @Test fun unknownProgramBetweenCreateAndTransfer() {
        val s = describe(TestTx(listOf(me), writableUnsigned = listOf(ata(me), ata(friendWallet)), readonlyUnsigned = listOf(friendWallet, usdc, system, token, ataProg, unknownProgram))
            .ix(Programs.ASSOCIATED_TOKEN, listOf(me, ata(friendWallet), friendWallet, usdc, system, token), byteArrayOf(1))
            .ix(Base58.encode(unknownProgram), listOf(me, ata(friendWallet)), byteArrayOf(7))
            .ix(Programs.TOKEN, listOf(ata(me), usdc, ata(friendWallet), me), transferChecked))
        val h = s.headlines.single()
        assertEquals(RecipientStatus.UNKNOWN, h.status)
        assertTrue(s.verifiedAtas.isEmpty())
    }

    /** SOL-R1 (round 3): details never show a tick for an address match. */
    @Test fun detailLabelsMatchSummary() {
        val own = describe(TestTx(listOf(me), writableUnsigned = listOf(ata(me), ata(friendWallet)), readonlyUnsigned = listOf(usdc, token))
            .ix(Programs.TOKEN, listOf(ata(friendWallet), usdc, ata(me), me), transferChecked))
        val labels = own.instructions.flatMap { it.fields }.map { it.label }
        assertTrue("Recipient wallet (address match)" in labels)
        assertTrue(labels.none { it.contains("✓") })
        val t22 = Base58.decode(Programs.TOKEN_2022)
        val proven = describe(TestTx(listOf(me), writableUnsigned = listOf(ata22(me), tokenAccount), readonlyUnsigned = listOf(usdc, t22))
            .ix(Programs.TOKEN_2022, listOf(tokenAccount, usdc, ata22(me), me), transferChecked))
        assertTrue(proven.instructions.flatMap { it.fields }.any { it.label == "Recipient wallet ✓" })
    }

    /** SOL-R1 (round 4): a Token-2022 instruction (transfer hook) or ATA RecoverNested in between voids the proof. */
    @Test fun token2022OrRecoverNestedBetweenVoidsProof() {
        val t22 = Base58.decode(Programs.TOKEN_2022)
        fun withBetween(program: String, accounts: List<ByteArray>, data: ByteArray) =
            describe(TestTx(listOf(me), writableUnsigned = listOf(ata(me), ata(friendWallet), tokenAccount), readonlyUnsigned = listOf(friendWallet, usdc, system, token, ataProg, t22, Base58.decode(Programs.MEMO)))
                .ix(Programs.ASSOCIATED_TOKEN, listOf(me, ata(friendWallet), friendWallet, usdc, system, token), byteArrayOf(1))
                .ix(program, accounts, data)
                .ix(Programs.TOKEN, listOf(ata(me), usdc, ata(friendWallet), me), transferChecked))
        val hook = withBetween(Programs.TOKEN_2022, listOf(tokenAccount, usdc, tokenAccount, me), transferChecked)
        assertEquals(RecipientStatus.UNKNOWN, hook.headlines.last().status)
        assertTrue(hook.verifiedAtas.isEmpty())
        val recover = withBetween(Programs.ASSOCIATED_TOKEN, listOf(me), byteArrayOf(2))
        assertEquals(RecipientStatus.UNKNOWN, recover.headlines.last().status)
        // SOL-R1 (round 5): a P-Token Batch (255) in between can hide a SetAuthority: address match only, red, not cached.
        val batch = withBetween(Programs.TOKEN, listOf(ata(friendWallet), me), byteArrayOf(0xff.toByte(), 2, 3, 6, 2, 1) + delegate)
        assertEquals(RecipientStatus.UNKNOWN, batch.headlines.last().status)
        assertTrue(batch.verifiedAtas.isEmpty())
        assertEquals(Risk.DANGER, batch.worstRisk)
        assertTrue(batch.unexplained.isNotEmpty())
        // A plain classic-token instruction (SyncNative) in between keeps the proof.
        val sync = withBetween(Programs.TOKEN, listOf(tokenAccount), byteArrayOf(17))
        assertEquals(RecipientStatus.PROVEN, sync.headlines.single().status)
        // So does a memo.
        val memo = withBetween(Programs.MEMO, listOf(me), "hi".toByteArray())
        assertEquals(RecipientStatus.PROVEN, memo.headlines.single().status)
        assertTrue(memo.verifiedAtas.isNotEmpty())
    }
}
