package org.coldsol.signer.crypto

import org.bouncycastle.crypto.ExtendedDigest
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.params.KeyParameter

/**
 * HMAC-SHA512 and PBKDF2-HMAC-SHA512 for secret keys (recovery words, seeds, chain codes) whose copies can be cleared.
 *
 * JCE's SecretKeySpec and Mac keep private copies of the key that cannot be overwritten, and BouncyCastle's
 * PKCS5S2ParametersGenerator keeps its keyed HMAC. Here the only copies are a key parameter, the HMAC pads and the
 * digest buffers, and all of them are overwritten before returning, also when an exception is thrown. The digest is
 * wrapped so it is not Memoable: HMac then keeps no saved keyed digest state that could not be cleared.
 * The output is the same as the standard algorithms (see the tests against BouncyCastle's own implementation).
 */
internal object SecretHmac {
    fun sha512(key: ByteArray, data: ByteArray): ByteArray = withMac(key) { mac ->
        mac.update(data, 0, data.size)
        ByteArray(64).also { mac.doFinal(it, 0) }
    }

    /** PBKDF2-HMAC-SHA512 producing a single 64-byte block, which is all BIP39 needs. */
    fun pbkdf2Sha512(password: ByteArray, salt: ByteArray, iterations: Int): ByteArray {
        require(iterations >= 1)
        return withMac(password) { mac ->
            val u = ByteArray(64)
            val t = ByteArray(64)
            try {
                mac.update(salt, 0, salt.size)
                mac.update(byteArrayOf(0, 0, 0, 1), 0, 4)
                mac.doFinal(u, 0)
                u.copyInto(t)
                repeat(iterations - 1) {
                    mac.update(u, 0, u.size)
                    mac.doFinal(u, 0)
                    for (i in t.indices) t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
                }
                t
            } catch (e: Throwable) {
                t.fill(0)
                throw e
            } finally {
                u.fill(0)
            }
        }
    }

    private class PlainSha512 : ExtendedDigest by SHA512Digest()

    private inline fun <T> withMac(key: ByteArray, block: (HMac) -> T): T {
        val mac = HMac(PlainSha512())
        // KeyParameter keeps its own copy of the key; getKey() returns that copy itself, so it can be cleared.
        val param = KeyParameter(key)
        try {
            mac.init(param)
            return block(mac)
        } finally {
            param.key.fill(0)
            // Re-keying with an empty key resets the digest and overwrites the key XOR ipad / opad buffers.
            mac.init(KeyParameter(ByteArray(0)))
        }
    }
}
