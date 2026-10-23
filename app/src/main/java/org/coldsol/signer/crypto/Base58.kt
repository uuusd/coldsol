package org.coldsol.signer.crypto

import java.math.BigInteger

object Base58 {
    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val BASE = BigInteger.valueOf(58)

    fun encode(input: ByteArray): String {
        val zeros = input.takeWhile { it == 0.toByte() }.size
        var n = BigInteger(1, input)
        val sb = StringBuilder()
        while (n.signum() > 0) {
            val qr = n.divideAndRemainder(BASE)
            sb.append(ALPHABET[qr[1].toInt()])
            n = qr[0]
        }
        repeat(zeros) { sb.append('1') }
        return sb.reverse().toString()
    }

    fun decode(input: String): ByteArray {
        var n = BigInteger.ZERO
        for (c in input) {
            val d = ALPHABET.indexOf(c)
            require(d >= 0) { "invalid base58 character '$c'" }
            n = n.multiply(BASE).add(BigInteger.valueOf(d.toLong()))
        }
        val bytes = n.toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        val zeros = input.takeWhile { it == '1' }.length
        return ByteArray(zeros) + bytes
    }
}

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0)
    return ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
