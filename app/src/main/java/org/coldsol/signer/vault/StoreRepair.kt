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

/** What start-up repair needs from the device, so the repair itself can be tested without one. */
interface RepairStorage {
    val prefs: SharedPreferences
    /** File names in the seed directory, or null when it cannot be read (then nothing is changed). */
    fun seedFiles(): List<String>?
    fun keyAliases(): List<String>
    fun hasSeed(id: String): Boolean
    fun wipe(id: String)
    fun wipeTemp(name: String)
    /** The single-wallet seed file or key of version 0.1 still exists. */
    fun legacyPresent(): Boolean = false
    /** Version 0.1's record has not been migrated yet: its seed is still in use. */
    fun legacyUnmigrated(): Boolean = false
    fun wipeLegacy() {}
}

/**
 * Start-up repair of the wallet index against the seed files and Keystore keys. Creating writes the seed before the
 * index and deleting removes the index before the seed, so an interrupted operation leaves either a record whose
 * seed is gone (unusable: dropped) or a seed, key or setting no record points to (wiped).
 */
object StoreRepair {
    /** Ids written by [WalletStore.newId]: 8 lowercase hex digits. Legacy names never match. */
    val ID = Regex("[0-9a-f]{8}")
    val SEED_FILE = Regex("seed-([0-9a-f]{8})\\.enc(\\.tmp)?")
    val KEY_ALIAS = Regex("coldsol-([0-9a-f]{8})-key-[0-9]+")

    class Plan(val dropRecords: Set<String>, val wipeIds: Set<String>)

    /**
     * [indexed] ids in the index, [withSeed] those of them whose seed file exists, [stored] ids found in seed file
     * names, key aliases and setting keys.
     */
    fun plan(indexed: List<String>, withSeed: Set<String>, stored: Set<String>): Plan {
        val drop = indexed.filter { it !in withSeed }.toSet()
        return Plan(drop, (stored - indexed.toSet()) + drop.filter { ID.matches(it) })
    }

    /** Ids named by setting keys ("<id>.name" and so on). */
    fun idsInSettings(keys: Set<String>): Set<String> =
        keys.mapNotNull { k -> k.substringBefore('.', "").takeIf { ID.matches(it) } }.toSet()

    /**
     * Runs the repair. Every step is retried at the next start if it fails, and no failure escapes: the wallet list
     * must open even when the storage misbehaves. Returns true when the index changed.
     */
    fun run(s: RepairStorage, idsKey: String): Boolean = runCatching {
        val files = s.seedFiles() ?: return false
        // A leftover .tmp is an interrupted save: the complete file (if any) is still in place.
        files.filter { it.endsWith(".tmp") && SEED_FILE.matches(it) }.forEach { runCatching { s.wipeTemp(it) } }
        fun indexed() = s.prefs.getString(idsKey, "")!!.split(",").filter { it.isNotEmpty() }
        val ids = indexed()
        val stored = files.mapNotNull { SEED_FILE.matchEntire(it)?.groupValues?.get(1) }.toSet() +
            runCatching { s.keyAliases() }.getOrDefault(emptyList()).mapNotNull { KEY_ALIAS.matchEntire(it)?.groupValues?.get(1) } +
            idsInSettings(s.prefs.all.keys)
        val plan = plan(ids, ids.filter { s.hasSeed(it) }.toSet(), stored)
        var changed = false
        if (plan.dropRecords.isNotEmpty() || plan.wipeIds.isNotEmpty()) {
            val clear = s.prefs.all.keys.filter { k -> (plan.dropRecords + plan.wipeIds).any { k.startsWith("$it.") } }
            // Index first, as in delete(): a crash after this leaves only orphans, which the next start wipes.
            s.prefs.commitOrRestore { clear.forEach { remove(it) }; putString(idsKey, (ids - plan.dropRecords).joinToString(",")) }
            changed = true
            plan.wipeIds.forEach { runCatching { s.wipe(it) } }
        }
        // Version 0.1's seed is used by a "<id>.legacy" record or by the unmigrated old record; otherwise it is the
        // remains of an interrupted delete.
        if (s.legacyPresent() && !s.legacyUnmigrated() && indexed().none { s.prefs.getBoolean("$it.legacy", false) })
            runCatching { s.wipeLegacy() }
        changed
    }.getOrDefault(false)

    /**
     * Version 0.1 kept a single wallet in the "vault" preferences with "seed.enc". Register it as the first wallet;
     * the old record is cleared only once the new one is on disk, so a failed write is retried at the next start.
     */
    fun migrateLegacy(prefs: SharedPreferences, old: SharedPreferences, idsKey: String) {
        val fp = old.getString("fp", null) ?: return
        if (prefs.getString(idsKey, "").isNullOrEmpty()) {
            val id = "w0"
            try {
                prefs.commitOrRestore {
                    putBoolean("$id.legacy", true)
                    putString("$id.name", "钱包 1")
                    putString("$id.fp", fp)
                    putString("$id.scheme", old.getString("scheme", PathScheme.BIP44_CHANGE.name))
                    putString("$id.pubkeys", old.getString("pubkeys", ""))
                    putBoolean("$id.strongbox", old.getBoolean("strongbox", false))
                    putBoolean("$id.pin_only", old.getBoolean("pin_only", false))
                    putString(idsKey, id)
                }
            } catch (_: StorageException) {
                return  // keep the old record: it is the only reference to the wallet
            }
        }
        old.edit().clear().commit()
    }
}
