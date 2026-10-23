package org.coldsol.signer.vault

import org.coldsol.signer.crypto.Base58
import org.coldsol.signer.crypto.DerivationPath
import org.coldsol.signer.crypto.Ed25519
import org.coldsol.signer.crypto.Slip10

/** The three Solana path layouts Keystone offers when connecting to Solflare. */
enum class PathScheme(val label: String, val description: String) {
    BIP44_CHANGE("m/44'/501'/n'/0'", "Phantom、Solflare、Backpack 等大多数钱包的默认路径"),
    BIP44("m/44'/501'/n'", "Solflare 旧版、部分钱包使用"),
    ROOT("m/44'/501'", "单一地址（Sollet / 部分 Ledger 用法）");

    fun path(index: Int): DerivationPath = when (this) {
        BIP44_CHANGE -> DerivationPath(listOf(44, 501, index, 0))
        BIP44 -> DerivationPath(listOf(44, 501, index))
        ROOT -> DerivationPath(listOf(44, 501))
    }

    val count: Int get() = if (this == ROOT) 1 else 10
}

class Account(val index: Int, val path: DerivationPath, val publicKey: ByteArray) {
    val address: String = Base58.encode(publicKey)
    val label: String get() = "账户 ${index + 1}"
}

object AccountDeriver {
    fun derive(seed: ByteArray, scheme: PathScheme, count: Int = scheme.count): List<Account> =
        (0 until count).map { i ->
            val path = scheme.path(i)
            val node = Slip10.derive(seed, path)
            try { Account(i, path, Ed25519.publicKey(node.key)) } finally { node.wipe() }
        }
}
