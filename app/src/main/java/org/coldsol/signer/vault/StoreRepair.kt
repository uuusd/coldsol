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
    throw StorageException("The data could not be written to storage (no space or an error). The operation was not completed")
}

/** [commitOrRestore] for records nothing depends on: false instead of an exception when the write failed. */
internal fun SharedPreferences.saved(block: SharedPreferences.Editor.() -> Unit): Boolean =
    try { commitOrRestore(block); true } catch (_: StorageException) { false }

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
 * Wallets being created or deleted, kept in their own preferences file. An entry names the operation, the wallet
 * and the generation of the index it was started against. A seed or key is only ever wiped automatically when such
 * an entry proves that this very index (same generation) committed the delete or never committed the create:
 * an index that is missing, unreadable or was rebuilt since (new generation) never causes a wipe.
 */
object Journal {
    private const val KEY = "pending"
    /** Key of the index generation in the wallet preferences: random, written once with the first index entry. */
    const val GENERATION = "generation"

    enum class Op { CREATE, DELETE }

    data class Entry(val op: Op, val id: String, val generation: String) {
        fun encode() = "${op.name}:$id:$generation"
        companion object {
            fun decode(s: String): Entry? = s.split(":").takeIf { it.size == 3 }?.let { (o, i, g) ->
                runCatching { Entry(Op.valueOf(o), i, g) }.getOrNull()
            }
        }
    }

    fun entries(journal: SharedPreferences): Set<Entry> =
        journal.getStringSet(KEY, emptySet())!!.mapNotNull(Entry::decode).toSet()

    private fun raw(journal: SharedPreferences) = journal.getStringSet(KEY, emptySet())!!.toSet()

    /**
     * The index generation, created (and committed) if the index has none yet, together with an empty index when
     * there is none: an initialised index without wallets ("ids" present, empty) is then distinguishable from a lost
     * one, so even the very first create can be rolled back. Throws [StorageException] when it cannot be written:
     * no operation starts then.
     */
    fun generation(prefs: SharedPreferences, idsKey: String): String {
        prefs.getString(GENERATION, null)?.let { return it }
        val g = java.util.UUID.randomUUID().toString()
        prefs.commitOrRestore {
            putString(GENERATION, g)
            if (!prefs.contains(idsKey)) putString(idsKey, "")
        }
        return g
    }

    /** Throws [StorageException] when the entry is not on disk: the operation must not start then. */
    fun add(journal: SharedPreferences, entry: Entry) = journal.commitOrRestore { putStringSet(KEY, raw(journal) + entry.encode()) }

    /** Best effort: a stale entry can never cause a wipe (see [StoreRepair]). */
    fun remove(journal: SharedPreferences, entry: Entry) {
        runCatching { journal.commitOrRestore { putStringSet(KEY, raw(journal) - entry.encode()) } }
    }
}

/** What start-up repair needs from the device, so the repair itself can be tested without one. */
interface RepairStorage {
    val prefs: SharedPreferences
    val journal: SharedPreferences
    /** File names in the seed directory, or null when it cannot be read (then nothing is changed). */
    fun seedFiles(): List<String>?
    fun wipe(id: String)
    fun wipeTemp(name: String)
    /**
     * Whatever else must be gone before a delete counts as done; false when that write failed. For the legacy
     * wallet: its version 0.1 record, which would otherwise bring it back at the next start.
     */
    fun finishDelete(id: String): Boolean = true
}

/**
 * Start-up repair. A create journals CREATE, writes the seed, then adds the id to the index; a delete journals
 * DELETE, removes the id from the index, then wipes. Against an index of the entry's generation:
 * - id absent: the create never committed / the delete did: wipe the seed and key;
 * - id present: the create committed / the delete never did: keep it, drop the entry.
 * Any other case (no index, unreadable index, a rebuilt index of another generation, settings of the id still
 * present) keeps the seed: nothing is destroyed on the strength of something not being found. Records whose seed
 * is missing are not touched either (the list skips them).
 */
object StoreRepair {
    enum class Verdict {
        /** Same index, id absent and nothing of it left: the delete committed / the create never did. */
        ABSENT,
        /** Same index, id listed: the create committed / the delete never did. */
        PRESENT,
        /** Started against another index generation: whether it committed cannot be known (the seed is kept). */
        STALE,
        /** No or incomplete index, or settings of the id still present: decide nothing now. */
        UNKNOWN,
    }

    /** The one test of "did this operation commit", used by the repair and by the legacy migration alike. */
    fun verdict(prefs: SharedPreferences, idsKey: String, e: Journal.Entry): Verdict {
        val generation = prefs.getString(Journal.GENERATION, null)
        if (generation == null || !prefs.contains(idsKey)) return Verdict.UNKNOWN
        if (e.generation != generation) return Verdict.STALE
        if (e.id in prefs.getString(idsKey, "")!!.split(",")) return Verdict.PRESENT
        if (prefs.all.keys.any { it.startsWith("${e.id}.") }) return Verdict.UNKNOWN
        return Verdict.ABSENT
    }

    val SEED_FILE = Regex("seed-([0-9a-f]{8})\\.enc(\\.tmp)?")

    /** Ids of complete seed files in [files] that are neither in the index nor part of an open journal entry. */
    fun unrecorded(files: List<String>, ids: List<String>, journalled: List<String>): List<String> =
        files.filter { !it.endsWith(".tmp") }.mapNotNull { if (it == "seed.enc") "w0" else SEED_FILE.matchEntire(it)?.groupValues?.get(1) }
            .filter { it !in ids && it !in journalled }.sorted()

    /** Runs the repair; no failure escapes, so the wallet list always opens. Returns true when anything was wiped. */
    fun run(s: RepairStorage, idsKey: String): Boolean = runCatching {
        val files = s.seedFiles() ?: return false
        // A leftover .tmp is an interrupted save: the complete file (if any) is still in place.
        files.filter { it.endsWith(".tmp") && SEED_FILE.matches(it) }.forEach { runCatching { s.wipeTemp(it) } }
        var wiped = false
        for (e in Journal.entries(s.journal)) {
            when (verdict(s.prefs, idsKey, e)) {
                Verdict.STALE, Verdict.PRESENT -> Journal.remove(s.journal, e)
                // An unreadable or damaged settings file looks exactly like this: wipe nothing, keep the entry.
                Verdict.UNKNOWN -> {}
                Verdict.ABSENT -> runCatching {
                    s.wipe(e.id); wiped = true
                    // Keep the entry until the delete is complete on disk: it is retried at the next start, and
                    // while it exists the legacy migration will not bring the wallet back.
                    if (s.finishDelete(e.id)) Journal.remove(s.journal, e)
                }
            }
        }
        wiped
    }.getOrDefault(false)

    /**
     * Version 0.1 kept a single wallet in the "vault" preferences with "seed.enc". It becomes wallet "w0" (its seed
     * stays where it is). The old record is cleared only after the index is read back and holds that same wallet.
     */
    fun migrateLegacy(prefs: SharedPreferences, old: SharedPreferences, idsKey: String, journal: SharedPreferences) {
        val fp = old.getString("fp", null) ?: return
        val id = "w0"
        // A pending delete of the legacy wallet decides with the same test as the repair: committed → do not bring
        // it back (the repair finishes the delete); cannot tell → change nothing, keep the old record and the entry.
        val deletes = Journal.entries(journal).filter { it.op == Journal.Op.DELETE && it.id == id }.map { verdict(prefs, idsKey, it) }
        if (Verdict.ABSENT in deletes) { old.edit().clear().commit(); return }
        if (Verdict.UNKNOWN in deletes) return
        fun migrated() = id in prefs.getString(idsKey, "")!!.split(",") &&
            prefs.getBoolean("$id.legacy", false) && prefs.getString("$id.fp", null) == fp
        if (!migrated()) {
            val ids = prefs.getString(idsKey, "")!!.split(",").filter { it.isNotEmpty() && it != id }
            try {
                prefs.commitOrRestore {
                    putBoolean("$id.legacy", true)
                    putString("$id.name", prefs.getString("$id.name", null) ?: "Wallet 1")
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
