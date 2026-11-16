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
    class OffchainMessage(override val account: Account, override val origin: String?, val text: String?, val hex: String) : Review()
}

class RejectedException(message: String) : Exception(message)

/** Everything that decides whether a request may be signed. Pure Kotlin so it can be unit tested. */
object SignLogic {
    private const val MAX_TEXT = 4000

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
        return Review.OffchainMessage(account, req.origin, printableText(req.signData), req.signData.toHex().let {
            if (it.length > MAX_TEXT) it.take(MAX_TEXT) + "…" else it
        })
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
        return if (text.length > MAX_TEXT) text.take(MAX_TEXT) + "…" else text
    }
}
