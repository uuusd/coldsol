package org.coldsol.signer.vault

import org.coldsol.signer.crypto.Ed25519
import org.coldsol.signer.crypto.Slip10
import org.coldsol.signer.crypto.toHex
import org.coldsol.signer.solana.Describer
import org.coldsol.signer.solana.KnownAta
import org.coldsol.signer.solana.Message
import org.coldsol.signer.solana.TxSummary
import org.coldsol.signer.ur.KeystoneUr

sealed class Review {
    abstract val account: Account
    abstract val origin: String?

    class Transaction(override val account: Account, override val origin: String?, val summary: TxSummary) : Review()
    class OffchainMessage(
        override val account: Account,
        override val origin: String?,
        /** The whole message body as text, or null when it is not plain printable text. */
        val text: String?,
        /** Hex of the whole signed payload (never truncated: longer messages are refused). */
        val hex: String,
        /** Number of bytes the signature covers. */
        val size: Int,
        /** Decoded header of the standard off-chain format, or null for a raw message. */
        val header: List<Pair<String, String>>? = null,
    ) : Review() {
        /** Not readable text: the user cannot tell what it means, so signing needs an explicit tick. */
        val binary: Boolean get() = text == null
    }
}

class RejectedException(message: String) : Exception(message)

/** Everything that decides whether a request may be signed. Pure Kotlin so it can be unit tested. */
object SignLogic {
    /** 2 KiB shows whole on screen as hex (4096 digits) or text. */
    private const val MAX_MESSAGE_BYTES = 2048

    /**
     * @param ownLabels labels for every address this device controls (all wallets), used to mark own accounts.
     * @param known address book of previously verified token accounts.
     * @param history how many transfers were signed to each recipient wallet before.
     */
    fun review(
        req: KeystoneUr.SignRequest,
        masterFingerprint: ByteArray,
        accounts: List<Account>,
        ownLabels: Map<String, String> = accounts.associate { it.address to "本钱包 ${it.label}" },
        known: Map<String, KnownAta> = emptyMap(),
        history: Map<String, Int> = emptyMap(),
    ): Review {
        val fp = req.sourceFingerprint ?: throw RejectedException("请求中缺少主指纹，拒绝签名")
        if (!fp.contentEquals(masterFingerprint)) {
            throw RejectedException("主指纹不匹配（请求 ${fp.toHex()}，本机 ${masterFingerprint.toHex()}）。这个请求不是发给本钱包的，或 Solflare 连接的是另一套助记词。")
        }
        val account = accounts.firstOrNull { it.path == req.path }
            ?: throw RejectedException("请求的路径 ${req.path} 不在本机已同步的账户中")
        // The optional address is a raw public key; a base58 string is accepted too. Anything else is rejected
        // rather than ignored.
        req.address?.takeIf { it.isNotEmpty() }?.let { addr ->
            val matches = if (addr.size == 32) addr.contentEquals(account.publicKey) else String(addr, Charsets.UTF_8) == account.address
            if (!matches) throw RejectedException("请求中的地址与路径对应的地址不一致")
        }

        val parsed = runCatching { Message.parse(req.signData) }.getOrNull()

        if (parsed != null) {
            if (parsed.signers.none { it.contentEquals(account.publicKey) }) {
                throw RejectedException("此交易不需要 ${account.label} 签名（签名者列表中没有该地址）")
            }
            return Review.Transaction(account, req.origin, Describer(ownLabels, known, history).describe(parsed))
        }
        if (req.signType == KeystoneUr.SIGN_TYPE_TRANSACTION) {
            throw RejectedException("无法解析交易数据（格式不支持或已损坏），拒绝盲签")
        }
        if (req.signType != KeystoneUr.SIGN_TYPE_MESSAGE) throw RejectedException("未知的签名类型 ${req.signType}")
        // Any transaction this key can sign must list its public key among the static account keys, so a
        // "message" containing it may be a transaction in a format this parser does not know (e.g. a newer
        // version) - signing it would be blind signing. The standard off-chain message format starts with a
        // prefix no transaction can have, so it is allowed even though its header lists the signer.
        if (!req.signData.startsWith(OFFCHAIN_PREFIX) && req.signData.contains(account.publicKey)) {
            throw RejectedException("这条“消息”里包含本账户的公钥，可能是一笔伪装成消息的交易，拒绝签名")
        }
        // Everything signed must be on screen: a message too long to show whole is refused, never cut short.
        if (req.signData.size > MAX_MESSAGE_BYTES) {
            throw RejectedException("消息过长（${req.signData.size} 字节），本机无法完整显示，拒绝签名")
        }
        if (req.signData.startsWith(OFFCHAIN_PREFIX)) {
            val (header, body) = offchain(req.signData, account)
            return Review.OffchainMessage(account, req.origin, printableText(body), req.signData.toHex(), req.signData.size, header)
        }
        return Review.OffchainMessage(account, req.origin, printableText(req.signData), req.signData.toHex(), req.signData.size)
    }

    /**
     * Splits a standard off-chain message into its header fields and body. Two layouts are in use: the current
     * one (version, application domain, format, signers, length) and the original agave one (version, format,
     * length). The declared length must match the body exactly; anything else is refused.
     */
    private fun offchain(data: ByteArray, account: Account): Pair<List<Pair<String, String>>, ByteArray> {
        val p = OFFCHAIN_PREFIX.size
        fun u8(i: Int) = data[i].toInt() and 0xff
        fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
        if (data.size < p + 4 || u8(p) != 0) throw RejectedException("不支持的链下消息版本，拒绝签名")
        val formatName = { f: Int -> when (f) { 0 -> "0（ASCII）"; 1 -> "1（UTF-8，限长）"; 2 -> "2（UTF-8，扩展）"; else -> throw RejectedException("链下消息格式 $f 未知，拒绝签名") } }
        // Current layout: version, 32-byte application domain, format, signer count, signers, u16 length.
        val signersAt = p + 1 + 32 + 2
        if (data.size >= signersAt) {
            val count = u8(p + 1 + 32 + 1)
            val lenAt = signersAt + 32 * count
            if (count > 0 && data.size >= lenAt + 2 && u16(lenAt) == data.size - lenAt - 2) {
                val signers = (0 until count).map { data.copyOfRange(signersAt + 32 * it, signersAt + 32 * it + 32) }
                if (signers.none { it.contentEquals(account.publicKey) }) throw RejectedException("链下消息的签名者列表中没有 ${account.label}，拒绝签名")
                val header = listOf(
                    "格式" to formatName(u8(p + 33)),
                    "应用域" to data.copyOfRange(p + 1, p + 33).toHex(),
                    "签名者" to signers.joinToString("\n") { org.coldsol.signer.crypto.Base58.encode(it) },
                )
                return header to data.copyOfRange(lenAt + 2, data.size)
            }
        }
        // Original layout: version, format, u16 length.
        if (u16(p + 2) == data.size - p - 4) return listOf("格式" to formatName(u8(p + 1))) to data.copyOfRange(p + 4, data.size)
        throw RejectedException("链下消息的头部与长度不符，拒绝签名")
    }

    /** Derives the key, checks it matches the reviewed account and signs the exact bytes that were reviewed. */
    fun sign(seed: ByteArray, account: Account, signData: ByteArray): ByteArray {
        val node = Slip10.derive(seed, account.path)
        try {
            val pub = Ed25519.publicKey(node.key)
            if (!pub.contentEquals(account.publicKey)) throw RejectedException("派生出的公钥与已同步账户不一致，拒绝签名")
            val sig = Ed25519.sign(node.key, signData)
            check(Ed25519.verify(pub, signData, sig)) { "签名自检失败" }
            return sig
        } finally {
            node.wipe()
        }
    }

    /** "\xffsolana offchain", the signing domain of the Solana off-chain message format. */
    private val OFFCHAIN_PREFIX = byteArrayOf(0xff.toByte()) + "solana offchain".toByteArray()

    private fun ByteArray.startsWith(prefix: ByteArray) = size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    private fun ByteArray.contains(needle: ByteArray): Boolean =
        (0..size - needle.size).any { start -> needle.indices.all { this[start + it] == needle[it] } }

    private fun printableText(data: ByteArray): String? {
        val decoder = Charsets.UTF_8.newDecoder()
        val text = runCatching { decoder.decode(java.nio.ByteBuffer.wrap(data)).toString() }.getOrNull() ?: return null
        // Control and invisible formatting characters (bidi overrides, zero-width) could make the text
        // look different from what is signed, so such messages are only shown as hex.
        if (text.any { (it.isISOControl() && it != '\n' && it != '\r' && it != '\t') || Character.getType(it) == Character.FORMAT.toInt() }) return null
        return text
    }
}
