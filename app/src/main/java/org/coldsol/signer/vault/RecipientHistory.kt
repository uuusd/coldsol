package org.coldsol.signer.vault

import android.content.Context

/**
 * Recipient wallets this device has signed payments to, with a count. Used to tell a first-time recipient from a
 * known one and to flag look-alike (address-poisoning) recipients. Public data only.
 */
class RecipientHistory(context: Context) {
    private val prefs = context.getSharedPreferences("recipients", Context.MODE_PRIVATE)

    fun all(): Map<String, Int> = prefs.all.mapNotNull { (k, v) -> (v as? Int)?.let { k to it } }.toMap()

    /** Returns false when the write did not reach the disk. */
    fun remember(recipients: Collection<String>): Boolean {
        if (recipients.isEmpty()) return true
        return prefs.saved { recipients.distinct().forEach { a -> putInt(a, prefs.getInt(a, 0) + 1) } }
    }

    /** False when the records could not be cleared; they are then still shown. */
    fun clear(): Boolean = prefs.saved { clear() }

    val size: Int get() = prefs.all.size
}
