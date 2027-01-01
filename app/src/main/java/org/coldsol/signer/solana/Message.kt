package org.coldsol.signer.solana

/** A serialized Solana message (legacy or v0), parsed strictly: trailing bytes are rejected. */
class Message(
    val version: Int?,
    val numRequiredSignatures: Int,
    val numReadonlySigned: Int,
    val numReadonlyUnsigned: Int,
    val accountKeys: List<ByteArray>,
    val recentBlockhash: ByteArray,
    val instructions: List<Instruction>,
    val lookups: List<Lookup>,
) {
    class Instruction(val programIdIndex: Int, val accounts: IntArray, val data: ByteArray)
    class Lookup(val table: ByteArray, val writable: IntArray, val readonly: IntArray)

    val signers: List<ByteArray> get() = accountKeys.take(numRequiredSignatures)

    /** Total accounts addressable by instructions: static keys, then lookup writable, then lookup readonly. */
    val totalAccounts: Int get() = accountKeys.size + lookups.sumOf { it.writable.size } + lookups.sumOf { it.readonly.size }

    companion object {
        /** Solana's packet data size: the largest transaction the network accepts. */
        const val MAX_TRANSACTION_BYTES = 1232

        fun parse(data: ByteArray): Message {
            val r = Reader(data)
            val first = r.u8()
            val version: Int?
            val numRequired: Int
            if (first and 0x80 != 0) {
                version = first and 0x7f
                if (version != 0) throw IllegalArgumentException("Unsupported transaction version v$version")
                numRequired = r.u8()
            } else {
                version = null
                numRequired = first
            }
            val roSigned = r.u8()
            val roUnsigned = r.u8()
            val keys = List(r.compactU16()) { r.bytes(32) }
            val blockhash = r.bytes(32)
            val instructions = List(r.compactU16()) {
                val program = r.u8()
                val accounts = IntArray(r.compactU16()) { r.u8() }
                Instruction(program, accounts, r.bytes(r.compactU16()))
            }
            val lookups = if (version == 0) List(r.compactU16()) {
                val table = r.bytes(32)
                val w = IntArray(r.compactU16()) { r.u8() }
                Lookup(table, w, IntArray(r.compactU16()) { r.u8() })
            } else emptyList()
            if (r.remaining != 0) throw IllegalArgumentException("Trailing bytes after the transaction data")

            val msg = Message(version, numRequired, roSigned, roUnsigned, keys, blockhash, instructions, lookups)
            require(numRequired in 1..keys.size) { "Invalid number of signers" }
            // A transaction (signature count, signatures, message) must fit in one 1232-byte packet.
            require(1 + 64 * numRequired + data.size <= MAX_TRANSACTION_BYTES) { "The transaction exceeds the size limit of $MAX_TRANSACTION_BYTES bytes" }
            require(msg.totalAccounts <= 256) { "More than 256 accounts" }
            require(roSigned < numRequired) { "Invalid number of read-only signers" }
            require(roUnsigned <= keys.size - numRequired) { "Invalid number of read-only accounts" }
            for (ix in instructions) {
                require(ix.programIdIndex in 1 until keys.size) { "Invalid program ID index" }
                require(ix.accounts.all { it < msg.totalAccounts }) { "Account index out of bounds" }
            }
            return msg
        }
    }
}

internal class Reader(private val data: ByteArray) {
    private var pos = 0
    val remaining: Int get() = data.size - pos

    fun u8(): Int {
        if (pos >= data.size) throw IllegalArgumentException("The transaction data is truncated")
        return data[pos++].toInt() and 0xff
    }

    fun bytes(n: Int): ByteArray {
        if (n < 0 || n > remaining) throw IllegalArgumentException("The transaction data is truncated")
        return data.copyOfRange(pos, pos + n).also { pos += n }
    }

    fun compactU16(): Int {
        var value = 0
        for (i in 0 until 3) {
            val b = u8()
            value = value or ((b and 0x7f) shl (7 * i))
            if (b and 0x80 == 0) {
                if (i > 0 && b == 0) throw IllegalArgumentException("Non-canonical compact-u16 encoding")
                // The third byte carries only bits 14–15.
                if (i == 2 && b > 0x03) throw IllegalArgumentException("compact-u16 exceeds 16 bits")
                return value
            }
        }
        throw IllegalArgumentException("compact-u16 is too long")
    }
}
