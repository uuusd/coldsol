package org.coldsol.signer.solana

import org.coldsol.signer.crypto.Base58
import java.math.BigInteger
import java.security.MessageDigest

/** Program-derived addresses, matching PublicKey.findProgramAddressSync in @solana/web3.js. */
object Pda {
    fun find(seeds: List<ByteArray>, programId: ByteArray): ByteArray {
        for (bump in 255 downTo 0) {
            val sha = MessageDigest.getInstance("SHA-256")
            seeds.forEach { sha.update(it) }
            sha.update(bump.toByte())
            sha.update(programId)
            sha.update("ProgramDerivedAddress".toByteArray())
            val candidate = sha.digest()
            if (!isOnCurve(candidate)) return candidate
        }
        throw IllegalStateException("no viable bump")
    }

    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val D: BigInteger = BigInteger.valueOf(-121665).mod(P).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val HALF: BigInteger = P.subtract(BigInteger.ONE).shiftRight(1)

    /**
     * Same rule as Solana (curve25519-dalek's CompressedEdwardsY::decompress): the top bit is the sign of x, y is
     * taken mod p (non-canonical encodings allowed), and the point exists when (y^2 - 1) / (d y^2 + 1) is a square.
     * Small-order points count as on the curve, unlike BouncyCastle's public key validation.
     */
    fun isOnCurve(key: ByteArray): Boolean {
        require(key.size == 32)
        val be = key.reversedArray()
        be[0] = (be[0].toInt() and 0x7f).toByte()
        val y = BigInteger(1, be).mod(P)
        val yy = y.multiply(y).mod(P)
        val u = yy.subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(yy).add(BigInteger.ONE).mod(P) // never 0: -1/d is not a square
        val xx = u.multiply(v.modInverse(P)).mod(P)
        return xx.signum() == 0 || xx.modPow(HALF, P) == BigInteger.ONE
    }

    /** Associated token account of [owner] for [mint] under [tokenProgram] (classic or Token-2022). */
    fun associatedTokenAccount(owner: String, mint: String, tokenProgram: String): String =
        Base58.encode(find(
            listOf(Base58.decode(owner), Base58.decode(tokenProgram), Base58.decode(mint)),
            Base58.decode(Programs.ASSOCIATED_TOKEN),
        ))
}
