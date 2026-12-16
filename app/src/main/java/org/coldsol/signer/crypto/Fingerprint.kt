package org.coldsol.signer.crypto

import org.bouncycastle.crypto.digests.RIPEMD160Digest
import org.bouncycastle.crypto.ec.CustomNamedCurves
import java.math.BigInteger
import java.security.MessageDigest

/**
 * BIP32 (secp256k1) master key fingerprint. Keystone identifies a wallet by this value
 * even for Solana, so Solflare echoes it back in every sign request.
 */
object Fingerprint {
    fun master(seed: ByteArray): ByteArray {
        val i = SecretHmac.sha512("Bitcoin seed".toByteArray(), seed)
        val left = i.copyOfRange(0, 32)
        // The BigInteger (the master private key) cannot be cleared; the byte arrays it was made from are.
        val k = try { BigInteger(1, left) } finally { i.fill(0); left.fill(0) }
        val curve = CustomNamedCurves.getByName("secp256k1")
        val pub = curve.g.multiply(k).normalize().getEncoded(true)
        val sha = MessageDigest.getInstance("SHA-256").digest(pub)
        val ripemd = ByteArray(20)
        RIPEMD160Digest().run { update(sha, 0, sha.size); doFinal(ripemd, 0) }
        return ripemd.copyOfRange(0, 4)
    }
}
