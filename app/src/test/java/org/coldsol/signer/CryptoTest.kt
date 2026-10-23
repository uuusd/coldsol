package org.coldsol.signer

import org.coldsol.signer.crypto.Base58
import org.coldsol.signer.crypto.Bip39
import org.coldsol.signer.crypto.DerivationPath
import org.coldsol.signer.crypto.Ed25519
import org.coldsol.signer.crypto.Fingerprint
import org.coldsol.signer.crypto.Slip10
import org.coldsol.signer.crypto.hexToBytes
import org.coldsol.signer.crypto.toHex
import org.coldsol.signer.vault.AccountDeriver
import org.coldsol.signer.vault.PathScheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

val ABANDON = (List(11) { "abandon" } + "about")
val bip39 = Bip39(File("src/main/assets/bip39_english.txt").readLines().map { it.trim() }.filter { it.isNotEmpty() })

class CryptoTest {
    @Test fun bip39Vectors() {
        assertNull(bip39.validate(ABANDON))
        assertNotNull(bip39.validate(List(12) { "abandon" }))
        assertNotNull(bip39.validate(List(11) { "abandon" }))
        assertEquals(ABANDON, bip39.fromEntropy(ByteArray(16)))
        assertEquals(
            "c55257c360c07c72029aebc1b53c05ed0362ada38ead3e3e9efa3708e53495531f09a6987599d18264c1e1c92f2cf141630c7a3c4ab7c81b2f001698e7463b04",
            Bip39.toSeed(ABANDON, "TREZOR").toHex(),
        )
        val generated = bip39.generate()
        assertEquals(24, generated.size)
        assertNull(bip39.validate(generated))
        assertEquals(ABANDON, Bip39.normalize("  Abandon abandon abandon abandon abandon abandon\nabandon abandon abandon abandon abandon ABOUT "))
    }

    @Test fun slip10Ed25519Vector1() {
        val seed = "000102030405060708090a0b0c0d0e0f".hexToBytes()
        val m = Slip10.master(seed)
        assertEquals("2b4be7f19ee27bbf30c667b642d5f4aa69fd169872f8fc3059c08ebae2eb19e7", m.key.toHex())
        assertEquals("90046a93de5380a72b5e45010748567d5ea02bbf6522f979e05c0d8d8ca9fffb", m.chainCode.toHex())
        assertEquals("a4b2856bfec510abab89753fac1ac0e1112364e7d250545963f135f2a33188ed", Ed25519.publicKey(m.key).toHex())
        val c = Slip10.derive(seed, DerivationPath.parse("m/0'"))
        assertEquals("68e0fe46dfb67e368c75379acec591dad19df3cde26e63b93a8e704f1dade7a3", c.key.toHex())
        assertEquals("8c8a13df77a28f3445213a0f432fde644acaa215fc72dcdf300d5efaa85d350c", Ed25519.publicKey(c.key).toHex())
    }

    @Test fun ed25519Rfc8032() {
        val sk = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60".hexToBytes()
        assertEquals("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", Ed25519.publicKey(sk).toHex())
        assertEquals(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
            Ed25519.sign(sk, ByteArray(0)).toHex(),
        )
    }

    @Test fun solanaAddressesMatchIndependentImplementation() {
        val seed = Bip39.toSeed(ABANDON, "")
        assertEquals("73c5da0a", Fingerprint.master(seed).toHex())
        val change = AccountDeriver.derive(seed, PathScheme.BIP44_CHANGE, 2)
        assertEquals("HAgk14JpMQLgt6rVgv7cBQFJWFto5Dqxi472uT3DKpqk", change[0].address)
        assertEquals("Hh8QwFUA6MtVu1qAoq12ucvFHNwCcVTV7hpWjeY1Hztb", change[1].address)
        assertEquals("GjJyeC1r2RgkuoCWMyPYkCWSGSGLcz266EaAkLA27AhL", AccountDeriver.derive(seed, PathScheme.BIP44, 1)[0].address)
        assertEquals("D2PPQSYFe83nDzk96FqGumVU8JA7J8vj2Rhjc2oXzEi5", AccountDeriver.derive(seed, PathScheme.ROOT)[0].address)
        assertEquals("m/44'/501'/0'/0'", change[0].path.toString())
    }

    @Test fun base58RoundTrip() {
        for (b in listOf(ByteArray(32), byteArrayOf(0, 0, 1, 2, 3), ByteArray(32) { it.toByte() })) {
            assertEquals(b.toHex(), Base58.decode(Base58.encode(b)).toHex())
        }
        assertEquals("11111111111111111111111111111111", Base58.encode(ByteArray(32)))
    }
}
