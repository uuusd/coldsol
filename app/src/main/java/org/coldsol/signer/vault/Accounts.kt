package org.coldsol.signer.vault

import org.coldsol.signer.crypto.Base58
import org.coldsol.signer.crypto.DerivationPath
import org.coldsol.signer.crypto.Ed25519
import org.coldsol.signer.crypto.Slip10

/** The three Solana path layouts Keystone offers when connecting to Solflare. */
enum class PathScheme(val label: String, val description: String) {
    BIP44_CHANGE("m/44'/501'/n'/0'", "Default path of Phantom, Solflare, Backpack and most wallets"),
    BIP44("m/44'/501'/n'", "Used by older Solflare versions and some wallets"),
    ROOT("m/44'/501'", "Single address (Sollet / some Ledger setups)");

    fun path(index: Int): DerivationPath = when (this) {
        BIP44_CHANGE -> DerivationPath(listOf(44, 501, index, 0))
        BIP44 -> DerivationPath(listOf(44, 501, index))
        ROOT -> DerivationPath(listOf(44, 501))
    }

    val count: Int get() = if (this == ROOT) 1 else 10
}

class Account(val index: Int, val path: DerivationPath, val publicKey: ByteArray) {
    val address: String = Base58.encode(publicKey)
    val label: String get() = "Account ${index + 1}"
}

object AccountDeriver {
    fun derive(seed: ByteArray, scheme: PathScheme, count: Int = scheme.count): List<Account> =
        (0 until count).map { i ->
            val path = scheme.path(i)
            val node = Slip10.derive(seed, path)
            try { Account(i, path, Ed25519.publicKey(node.key)) } finally { node.wipe() }
        }
}
