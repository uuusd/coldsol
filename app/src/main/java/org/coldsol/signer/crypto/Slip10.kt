package org.coldsol.signer.crypto

/** SLIP-0010 key derivation for ed25519 (hardened children only). */
object Slip10 {
    class Node(val key: ByteArray, val chainCode: ByteArray) {
        fun wipe() { key.fill(0); chainCode.fill(0) }
    }

    fun master(seed: ByteArray): Node = split(hmac("ed25519 seed".toByteArray(), seed))

    /** Every intermediate node and buffer is wiped, also when a step fails. */
    fun derive(seed: ByteArray, path: DerivationPath): Node {
        var node = master(seed)
        try {
            for (index in path.components) {
                val data = ByteArray(37)
                try {
                    data[0] = 0
                    node.key.copyInto(data, 1)
                    val i = index.toLong() or 0x80000000L
                    data[33] = (i shr 24).toByte(); data[34] = (i shr 16).toByte()
                    data[35] = (i shr 8).toByte(); data[36] = i.toByte()
                    val next = split(hmac(node.chainCode, data))
                    node.wipe()
                    node = next
                } finally {
                    data.fill(0)
                }
            }
        } catch (e: Throwable) {
            node.wipe()
            throw e
        }
        return node
    }

    private fun split(i: ByteArray): Node =
        try { Node(i.copyOfRange(0, 32), i.copyOfRange(32, 64)) } finally { i.fill(0) }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray = SecretHmac.sha512(key, data)
}

/** A BIP32-style path where every component is hardened (the only kind ed25519 supports). */
data class DerivationPath(val components: List<Int>) {
    override fun toString(): String = "m" + components.joinToString("") { "/$it'" }

    companion object {
        fun parse(path: String): DerivationPath {
            val parts = path.trim().removePrefix("m").removePrefix("M").removePrefix("/").split("/").filter { it.isNotEmpty() }
            return DerivationPath(parts.map { p ->
                require(p.endsWith("'") || p.endsWith("h")) { "ed25519 supports only hardened paths: $path" }
                val v = p.dropLast(1).toLong()
                require(v in 0 until 0x80000000L) { "Path index out of range: $path" }
                v.toInt()
            })
        }
    }
}
