package org.coldsol.signer.vault

import android.content.Context

/**
 * Recipient wallets this device has signed payments to, with a count. Used to tell a first-time recipient from a
 * known one and to flag look-alike (address-poisoning) recipients. Public data only.
 */
class RecipientHistory(context: Context) {
    private val prefs = context.getSharedPreferences("recipients", Context.MODE_PRIVATE)

    fun all(): Map<String, Int> = prefs.all.mapNotNull { (k, v) -> (v as? Int)?.let { k to it } }.toMap()

    fun remember(recipients: Collection<String>) {
        if (recipients.isEmpty()) return
        val edit = prefs.edit()
        recipients.distinct().forEach { a -> edit.putInt(a, prefs.getInt(a, 0) + 1) }
        edit.commit()
    }

    fun clear() { prefs.edit().clear().commit() }

    val size: Int get() = prefs.all.size
}
