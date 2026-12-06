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
 * Start-up repair of the wallet index against the seed files and Keystore keys. Creating writes the seed before the
 * index and deleting removes the index before the seed, so an interrupted operation leaves either a record whose
 * seed is gone (unusable: dropped) or a seed, key or setting no record points to (wiped). Pure, for testing.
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
}
