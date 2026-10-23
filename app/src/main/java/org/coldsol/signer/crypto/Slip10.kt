package org.coldsol.signer.crypto

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** SLIP-0010 key derivation for ed25519 (hardened children only). */
object Slip10 {
    class Node(val key: ByteArray, val chainCode: ByteArray) {
        fun wipe() { key.fill(0); chainCode.fill(0) }
    }

    fun master(seed: ByteArray): Node = split(hmac("ed25519 seed".toByteArray(), seed))

    fun derive(seed: ByteArray, path: DerivationPath): Node {
        var node = master(seed)
        for (index in path.components) {
            val data = ByteArray(37)
            data[0] = 0
            node.key.copyInto(data, 1)
            val i = index.toLong() or 0x80000000L
            data[33] = (i shr 24).toByte(); data[34] = (i shr 16).toByte()
            data[35] = (i shr 8).toByte(); data[36] = i.toByte()
            val next = split(hmac(node.chainCode, data))
            data.fill(0)
            node.wipe()
            node = next
        }
        return node
    }

    private fun split(i: ByteArray): Node {
        val node = Node(i.copyOfRange(0, 32), i.copyOfRange(32, 64))
        i.fill(0)
        return node
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA512").run { init(SecretKeySpec(key, "HmacSHA512")); doFinal(data) }
}

/** A BIP32-style path where every component is hardened (the only kind ed25519 supports). */
data class DerivationPath(val components: List<Int>) {
    override fun toString(): String = "m" + components.joinToString("") { "/$it'" }

    companion object {
        fun parse(path: String): DerivationPath {
            val parts = path.trim().removePrefix("m").removePrefix("M").removePrefix("/").split("/").filter { it.isNotEmpty() }
            return DerivationPath(parts.map { p ->
                require(p.endsWith("'") || p.endsWith("h")) { "ed25519 只支持硬化路径: $path" }
                val v = p.dropLast(1).toLong()
                require(v in 0 until 0x80000000L) { "路径索引越界: $path" }
                v.toInt()
            })
        }
    }
}
