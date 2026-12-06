package org.coldsol.signer.vault

import android.content.SharedPreferences

/**
 * Android applies an edit to the in-memory preferences before writing them to disk, so a failed commit() still
 * leaves the new values visible to this process. Snapshot first; on failure put the old values back in memory
 * (best effort on disk) and report the failure, so the process never acts on a change that is not on disk.
 */
internal fun SharedPreferences.commitOrRestore(block: SharedPreferences.Editor.() -> Unit) {
    val before = HashMap(all)
    if (edit().also(block).commit()) return
    val undo = edit()
    all.keys.filter { it !in before }.forEach { undo.remove(it) }
    before.forEach { (k, v) -> undo.putValue(k, v) }
    undo.commit()
    throw StorageException("数据未能写入本机存储（存储空间不足或出错），操作没有完成")
}

@Suppress("UNCHECKED_CAST")
private fun SharedPreferences.Editor.putValue(key: String, v: Any?) {
    when (v) {
        is String -> putString(key, v)
        is Boolean -> putBoolean(key, v)
        is Int -> putInt(key, v)
        is Long -> putLong(key, v)
        is Float -> putFloat(key, v)
        is Set<*> -> putStringSet(key, v as Set<String>)
        null -> remove(key)
    }
}

/**
 * Wallets being created or deleted, kept in their own preferences file. A seed or key is only ever wiped
 * automatically when this journal names it: an index that reads as empty or damaged never causes a wipe.
 */
object Journal {
    private const val KEY = "pending"

    fun pending(journal: SharedPreferences): Set<String> = journal.getStringSet(KEY, emptySet())!!.toSet()

    /** Throws [StorageException] when the entry is not on disk: the operation must not start then. */
    fun add(journal: SharedPreferences, id: String) = journal.commitOrRestore { putStringSet(KEY, pending(journal) + id) }

    /** Best effort: a stale entry only makes the next start check that wallet again. */
    fun remove(journal: SharedPreferences, id: String) { runCatching { journal.commitOrRestore { putStringSet(KEY, pending(journal) - id) } } }
}

/** What start-up repair needs from the device, so the repair itself can be tested without one. */
interface RepairStorage {
    val prefs: SharedPreferences
    val journal: SharedPreferences
    /** File names in the seed directory, or null when it cannot be read (then nothing is changed). */
    fun seedFiles(): List<String>?
    fun wipe(id: String)
    fun wipeTemp(name: String)
}

/**
 * Start-up repair. Creating journals the id, writes the seed, then the index; deleting journals the id, removes the
 * index entry, then wipes. A journalled id that is not in the index is therefore an interrupted create or delete,
 * and only such an id is wiped. Records whose seed is missing are not touched (the list just skips them), and seeds
 * nobody journalled are left alone: no automatic step destroys data on the strength of something not being found.
 */
object StoreRepair {
    val SEED_FILE = Regex("seed-([0-9a-f]{8})\\.enc(\\.tmp)?")

    /** Runs the repair; no failure escapes, so the wallet list always opens. Returns true when anything was wiped. */
    fun run(s: RepairStorage, idsKey: String): Boolean = runCatching {
        val files = s.seedFiles() ?: return false
        // A leftover .tmp is an interrupted save: the complete file (if any) is still in place.
        files.filter { it.endsWith(".tmp") && SEED_FILE.matches(it) }.forEach { runCatching { s.wipeTemp(it) } }
        val pending = Journal.pending(s.journal)
        if (pending.isEmpty()) return false
        // No index at all: an unreadable or damaged settings file looks exactly like this. Wipe nothing.
        if (!s.prefs.contains(idsKey)) return false
        val ids = s.prefs.getString(idsKey, "")!!.split(",").filter { it.isNotEmpty() }.toSet()
        val keys = s.prefs.all.keys
        var wiped = false
        for (id in pending) {
            when {
                id in ids -> Journal.remove(s.journal, id)  // finished create, or a delete that never got going
                keys.any { it.startsWith("$id.") } -> {}   // inconsistent: leave it for a later start
                else -> runCatching { s.wipe(id); wiped = true; Journal.remove(s.journal, id) }
            }
        }
        wiped
    }.getOrDefault(false)

    /**
     * Version 0.1 kept a single wallet in the "vault" preferences with "seed.enc". It becomes wallet "w0" (its seed
     * stays where it is). The old record is cleared only after the index is read back and holds that same wallet.
     */
    fun migrateLegacy(prefs: SharedPreferences, old: SharedPreferences, idsKey: String) {
        val fp = old.getString("fp", null) ?: return
        val id = "w0"
        fun migrated() = id in prefs.getString(idsKey, "")!!.split(",") &&
            prefs.getBoolean("$id.legacy", false) && prefs.getString("$id.fp", null) == fp
        if (!migrated()) {
            val ids = prefs.getString(idsKey, "")!!.split(",").filter { it.isNotEmpty() && it != id }
            try {
                prefs.commitOrRestore {
                    putBoolean("$id.legacy", true)
                    putString("$id.name", prefs.getString("$id.name", null) ?: "钱包 1")
                    putString("$id.fp", fp)
                    putString("$id.scheme", old.getString("scheme", PathScheme.BIP44_CHANGE.name))
                    putString("$id.pubkeys", old.getString("pubkeys", ""))
                    putBoolean("$id.strongbox", old.getBoolean("strongbox", false))
                    putBoolean("$id.pin_only", old.getBoolean("pin_only", false))
                    putString(idsKey, (listOf(id) + ids).joinToString(","))
                }
            } catch (_: StorageException) {
                return  // keep the old record: it is the only reference to the wallet
            }
        }
        if (migrated()) old.edit().clear().commit()
    }
}
