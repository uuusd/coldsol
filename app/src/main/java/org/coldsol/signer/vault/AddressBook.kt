package org.coldsol.signer.vault

import android.content.Context
import org.coldsol.signer.solana.KnownAta

/**
 * Token accounts already proven (by PDA derivation) to belong to a given wallet, so later transfers
 * to the same recipient can show the wallet address even when the transaction does not create the
 * account. Every entry is re-derived before use, so a tampered entry can never mark a wrong account
 * as verified.
 */
class AddressBook(context: Context) {
    private val prefs = context.getSharedPreferences("address_book", Context.MODE_PRIVATE)

    fun all(): Map<String, KnownAta> = prefs.all.mapNotNull { (ata, v) ->
        val parts = (v as? String)?.split("|") ?: return@mapNotNull null
        if (parts.size != 3) null else ata to KnownAta(parts[0], parts[1], parts[2])
    }.toMap()

    /** Returns false when the write did not reach the disk. */
    fun remember(entries: Map<String, KnownAta>): Boolean {
        if (entries.isEmpty()) return true
        return prefs.saved { entries.forEach { (ata, k) -> putString(ata, "${k.owner}|${k.mint}|${k.tokenProgram}") } }
    }

    /** False when the records could not be cleared; they are then still shown. */
    fun clear(): Boolean = prefs.saved { clear() }

    val size: Int get() = prefs.all.size
}
