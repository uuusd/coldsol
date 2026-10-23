package org.coldsol.signer

import org.coldsol.signer.crypto.Base58
import java.io.ByteArrayOutputStream

/** Minimal message builder used by tests (mirrors @solana/web3.js compileMessage for simple cases). */
class TestTx(
    private val signers: List<ByteArray>,
    private val readonlyUnsigned: List<ByteArray> = emptyList(),
    private val writableUnsigned: List<ByteArray> = emptyList(),
    private val v0: Boolean = false,
    /** One lookup table with this many writable entries; instructions address them after the static keys. */
    private val lookupWritable: Int = 0,
) {
    private val keys = signers + writableUnsigned + readonlyUnsigned
    private val ixs = mutableListOf<Triple<Int, List<Int>, ByteArray>>()

    fun ix(program: String, accounts: List<ByteArray>, data: ByteArray) = apply {
        ixs += Triple(index(Base58.decode(program)), accounts.map { index(it) }, data)
    }

    /** Instruction whose accounts are raw indexes, so tests can reference lookup-table entries. */
    fun ixRaw(program: String, accounts: List<Int>, data: ByteArray) = apply {
        ixs += Triple(index(Base58.decode(program)), accounts, data)
    }

    fun indexOf(k: ByteArray) = index(k)
    val staticCount: Int get() = keys.size

    private fun index(k: ByteArray) = keys.indexOfFirst { it.contentEquals(k) }.also { require(it >= 0) { "key not in message" } }

    fun build(blockhash: ByteArray = ByteArray(32) { 7 }): ByteArray {
        val o = ByteArrayOutputStream()
        if (v0) o.write(0x80)
        o.write(signers.size); o.write(0); o.write(readonlyUnsigned.size)
        compact(o, keys.size); keys.forEach { o.write(it) }
        o.write(blockhash)
        compact(o, ixs.size)
        for ((p, a, d) in ixs) { o.write(p); compact(o, a.size); a.forEach { o.write(it) }; compact(o, d.size); o.write(d) }
        if (v0) {
            if (lookupWritable > 0) {
                compact(o, 1); o.write(ByteArray(32) { 0x42 })
                compact(o, lookupWritable); repeat(lookupWritable) { o.write(it) }
                compact(o, 0)
            } else compact(o, 0)
        }
        return o.toByteArray()
    }

    companion object {
        fun compact(o: ByteArrayOutputStream, v: Int) {
            var x = v
            while (true) { val b = x and 0x7f; x = x shr 7; if (x == 0) { o.write(b); return }; o.write(b or 0x80) }
        }
        fun u32(v: Long) = ByteArray(4) { (v shr (8 * it)).toByte() }
        fun u64(v: Long) = ByteArray(8) { (v shr (8 * it)).toByte() }
    }
}
