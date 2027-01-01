package org.coldsol.signer

import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator
import org.bouncycastle.crypto.params.KeyParameter
import org.coldsol.signer.crypto.Base58
import org.coldsol.signer.crypto.Bip39
import org.coldsol.signer.crypto.SecretHmac
import org.coldsol.signer.crypto.toHex
import org.coldsol.signer.solana.Describer
import org.coldsol.signer.solana.Message
import org.coldsol.signer.solana.Pda
import org.coldsol.signer.solana.Programs
import org.coldsol.signer.solana.Risk
import org.coldsol.signer.vault.AccountDeriver
import org.coldsol.signer.vault.PathScheme
import org.coldsol.signer.vault.UnlockSession
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.Normalizer
import java.util.Random
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Security review of 2026-12-16: clearable HMAC / PBKDF2, ATA rent in the summary, pre-unlock session. */
class AuditFixes20261216Test {
    private val rnd = Random(20261216)
    private fun bytes(n: Int) = ByteArray(n).also { rnd.nextBytes(it) }

    @Test fun hmacMatchesJce() {
        // Key lengths around the SHA-512 block size (128), where HMAC hashes the key first.
        for (len in listOf(1, 12, 32, 64, 127, 128, 129, 300)) {
            val key = bytes(len)
            val data = bytes(rnd.nextInt(200))
            val jce = Mac.getInstance("HmacSHA512").run { init(SecretKeySpec(key, "HmacSHA512")); doFinal(data) }
            assertEquals("key length $len", jce.toHex(), SecretHmac.sha512(key, data).toHex())
        }
    }

    @Test fun keyArgumentIsNotModified() {
        val key = bytes(64)
        val copy = key.copyOf()
        SecretHmac.sha512(key, bytes(10))
        SecretHmac.pbkdf2Sha512(key, bytes(10), 3)
        assertArrayEquals(copy, key)
    }

    @Test fun pbkdf2MatchesBouncyCastle() {
        val passphrases = listOf("", "TREZOR", "pässwörd", "\u5bc6\u7801 with spaces", "x".repeat(1024))
        for (pass in passphrases) {
            for (words in listOf(ABANDON, List(24) { "zoo" })) {
                val mnemonic = Normalizer.normalize(words.joinToString(" "), Normalizer.Form.NFKD).toByteArray()
                val salt = Normalizer.normalize("mnemonic$pass", Normalizer.Form.NFKD).toByteArray()
                val ref = PKCS5S2ParametersGenerator(SHA512Digest()).run {
                    init(mnemonic, salt, 2048)
                    (generateDerivedParameters(512) as KeyParameter).key
                }
                assertEquals(pass.take(10), ref.toHex(), Bip39.toSeed(words, pass).toHex())
            }
        }
    }

    @Test fun validateStillWorks() {
        assertNull(bip39.validate(ABANDON))
        assertTrue(bip39.validate(List(12) { "abandon" }) != null)
        assertEquals(24, bip39.generate().size)
    }

    // Creating someone else's associated token account: no token moves, but the payer funds the rent.
    private val me = AccountDeriver.derive(Bip39.toSeed(ABANDON, ""), PathScheme.BIP44_CHANGE)[0].publicKey
    private val usdc = Base58.decode("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
    private val friend = Base58.decode("5omQJtDUHA3gMFdHEQg1zZSvcBUVzey5WaKWYRmqF1Vj")
    private val friendAta = Base58.decode(Pda.associatedTokenAccount(Base58.encode(friend), Base58.encode(usdc), Programs.TOKEN))

    private fun createAta(data: ByteArray) = Describer(mapOf(Base58.encode(me) to "this wallet Account 1")).describe(Message.parse(
        TestTx(listOf(me), writableUnsigned = listOf(friendAta), readonlyUnsigned = listOf(friend, usdc, Base58.decode(Programs.SYSTEM), Base58.decode(Programs.TOKEN), Base58.decode(Programs.ASSOCIATED_TOKEN)))
            .ix(Programs.ASSOCIATED_TOKEN, listOf(me, friendAta, friend, usdc, Base58.decode(Programs.SYSTEM), Base58.decode(Programs.TOKEN)), data)
            .build()))

    @Test fun ataCreationShowsRentPayer() {
        for ((data, idempotent) in listOf(byteArrayOf(1) to true, byteArrayOf(0) to false, ByteArray(0) to false)) {
            val s = createAta(data)
            assertTrue(s.headlines.isEmpty())
            val c = s.accountCreations.single()
            assertTrue(c.payer, c.payer.startsWith(Base58.encode(me)))
            assertTrue(c.payer.contains("this wallet"))
            assertEquals(Base58.encode(friend), c.owner)
            assertEquals(idempotent, c.idempotent)
            assertEquals(Risk.INFO, s.worstRisk)
        }
    }

    @Test fun plainTransferHasNoCreation() {
        val s = Describer(emptyMap()).describe(Message.parse(TestTx(listOf(me), writableUnsigned = listOf(friend), readonlyUnsigned = listOf(Base58.decode(Programs.SYSTEM)))
            .ix(Programs.SYSTEM, listOf(me, friend), TestTx.u32(2) + TestTx.u64(1)).build()))
        assertTrue(s.accountCreations.isEmpty())
    }

    /** A lock (wipe) arriving while a pre-unlocked seed is being signed with must not zero that seed mid-use. */
    @Test fun wipeDuringConsumeDoesNotTouchSeedInUse() {
        val seed = ByteArray(64) { 1 }
        val session = UnlockSession("w1", seed, { 0L })
        val seen = session.consume { s -> session.wipe(); s.copyOf() }!!
        assertTrue(seen.all { it == 1.toByte() })
        assertTrue(seed.all { it == 0.toByte() })  // wiped after use
        assertFalse(session.isActive)
        assertNull(session.consume { it })
    }

    @Test fun wipeBeforeConsumeLeavesNothingToSign() {
        val session = UnlockSession("w1", ByteArray(64) { 1 }, { 0L })
        session.wipe()
        assertNull(session.consume { it })
    }
}
