package org.coldsol.signer.crypto

import org.bouncycastle.crypto.digests.RIPEMD160Digest
import org.bouncycastle.crypto.ec.CustomNamedCurves
import java.math.BigInteger
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * BIP32 (secp256k1) master key fingerprint. Keystone identifies a wallet by this value
 * even for Solana, so Solflare echoes it back in every sign request.
 */
object Fingerprint {
    fun master(seed: ByteArray): ByteArray {
        val i = Mac.getInstance("HmacSHA512").run {
            init(SecretKeySpec("Bitcoin seed".toByteArray(), "HmacSHA512"))
            doFinal(seed)
        }
        val k = BigInteger(1, i.copyOfRange(0, 32))
        i.fill(0)
        val curve = CustomNamedCurves.getByName("secp256k1")
        val pub = curve.g.multiply(k).normalize().getEncoded(true)
        val sha = MessageDigest.getInstance("SHA-256").digest(pub)
        val ripemd = ByteArray(20)
        RIPEMD160Digest().run { update(sha, 0, sha.size); doFinal(ripemd, 0) }
        return ripemd.copyOfRange(0, 4)
    }
}
