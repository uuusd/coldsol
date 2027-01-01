package org.coldsol.signer

import android.content.SharedPreferences
import org.coldsol.signer.vault.StorageException
import org.coldsol.signer.vault.Journal
import org.coldsol.signer.vault.RepairStorage
import org.coldsol.signer.vault.StoreRepair
import org.coldsol.signer.vault.commitOrRestore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** BOTH-R2: failed writes leave no in-memory change behind; start-up repair finds dangling records and orphans. */
class StoreRepairTest {
    /** Behaves like Android's SharedPreferencesImpl: the in-memory map changes before the (failing) disk write. */
    private class FakePrefs(var failCommits: Int = 0) : SharedPreferences {
        val map = HashMap<String, Any?>()
        override fun getAll(): Map<String, *> = HashMap(map)
        override fun getString(k: String, d: String?) = map[k] as String? ?: d
        override fun getStringSet(k: String, d: MutableSet<String>?) = @Suppress("UNCHECKED_CAST") (map[k] as MutableSet<String>?) ?: d
        override fun getInt(k: String, d: Int) = map[k] as Int? ?: d
        override fun getLong(k: String, d: Long) = map[k] as Long? ?: d
        override fun getFloat(k: String, d: Float) = map[k] as Float? ?: d
        override fun getBoolean(k: String, d: Boolean) = map[k] as Boolean? ?: d
        override fun contains(k: String) = k in map
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            val ops = ArrayList<(MutableMap<String, Any?>) -> Unit>()
            fun op(f: (MutableMap<String, Any?>) -> Unit) = apply { ops += f }
            override fun putString(k: String, v: String?) = op { it[k] = v }
            override fun putStringSet(k: String, v: MutableSet<String>?) = op { it[k] = v }
            override fun putInt(k: String, v: Int) = op { it[k] = v }
            override fun putLong(k: String, v: Long) = op { it[k] = v }
            override fun putFloat(k: String, v: Float) = op { it[k] = v }
            override fun putBoolean(k: String, v: Boolean) = op { it[k] = v }
            override fun remove(k: String) = op { it.remove(k) }
            override fun clear() = op { it.clear() }
            override fun commit(): Boolean { ops.forEach { it(map) }; return if (failCommits > 0) { failCommits--; false } else true }
            override fun apply() { commit() }
        }
    }

    @Test fun failedCommitRestoresMemory() {
        val p = FakePrefs()
        p.map["ids"] = "aaaaaaaa"; p.map["aaaaaaaa.name"] = "Wallet 1"; p.map["aaaaaaaa.pin_only"] = false
        val before = HashMap(p.map)
        p.failCommits = 1
        try {
            p.commitOrRestore { putString("ids", "aaaaaaaa,bbbbbbbb").putString("bbbbbbbb.name", "x").putBoolean("aaaaaaaa.pin_only", true).remove("aaaaaaaa.name") }
            fail("no exception")
        } catch (_: StorageException) {}
        assertEquals(before, p.map)
        p.commitOrRestore { putString("aaaaaaaa.name", "\u65b0") }
        assertEquals("\u65b0", p.map["aaaaaaaa.name"])
    }

    /** A device: seed files and key aliases by id; wiping removes both. */
    private class FakeStorage : RepairStorage {
        override val prefs = FakePrefs()
        override val journal = FakePrefs()
        val files = mutableSetOf<String>()
        val keys = mutableSetOf<String>()
        var tmpThrows = false
        var unreadable = false
        override fun seedFiles() = if (unreadable) null else files.toList()
        override fun wipe(id: String) { files.removeAll { it.startsWith("seed-$id.") }; keys.remove(id) }
        override fun wipeTemp(name: String) { if (tmpThrows) throw java.io.IOException("disk"); files -= name }
        fun addSeed(id: String) { files += "seed-$id.enc"; keys += id }
        fun index(vararg ids: String) {
            prefs.map["ids"] = ids.joinToString(","); prefs.map.putIfAbsent(Journal.GENERATION, "g1"); ids.forEach { prefs.map["$it.name"] = "x" }
        }
        /** Journal entries against generation [gen] (default: the current index's). */
        fun journal(vararg ids: String, op: Journal.Op = Journal.Op.DELETE, gen: String? = null) {
            journal.map["pending"] = ids.map { Journal.Entry(op, it, gen ?: prefs.map[Journal.GENERATION] as String? ?: "g1").encode() }.toMutableSet()
        }
    }

    private fun device() = FakeStorage().apply { addSeed("aaaaaaaa"); index("aaaaaaaa") }

    /** Killed after a create wrote the seed but before the index: journalled, so wiped. */
    @Test fun interruptedCreateIsWiped() {
        val d = device(); d.addSeed("bbbbbbbb"); d.journal("bbbbbbbb", op = Journal.Op.CREATE)
        assertTrue(StoreRepair.run(d, "ids"))
        assertTrue("seed-bbbbbbbb.enc" !in d.files && "bbbbbbbb" !in d.keys)
        assertTrue(Journal.entries(d.journal).isEmpty())
        assertTrue("seed-aaaaaaaa.enc" in d.files)
    }

    /** Killed after a delete removed the index entry but before wiping: finished at the next start. */
    @Test fun interruptedDeleteIsFinished() {
        val d = device(); d.addSeed("bbbbbbbb"); d.journal("bbbbbbbb")
        StoreRepair.run(d, "ids")
        assertTrue("seed-bbbbbbbb.enc" !in d.files)
    }

    /** A seed nobody journalled is never wiped, whatever the index says. */
    @Test fun unjournalledSeedIsKept() {
        val d = device(); d.addSeed("bbbbbbbb")
        assertTrue(!StoreRepair.run(d, "ids"))
        assertTrue("seed-bbbbbbbb.enc" in d.files && "bbbbbbbb" in d.keys)
    }

    /** BOTH-R2 (round 4): an index that reads as empty (damaged / unreadable settings) wipes nothing. */
    @Test fun missingIndexWipesNothing() {
        val d = FakeStorage(); d.addSeed("aaaaaaaa"); d.addSeed("bbbbbbbb"); d.journal("aaaaaaaa", "bbbbbbbb")
        assertTrue(!StoreRepair.run(d, "ids"))
        assertEquals(2, d.keys.size)
    }

    /** A journalled id that is still indexed (create finished, delete never started) is kept and un-journalled. */
    @Test fun indexedJournalEntryIsKept() {
        val d = device(); d.journal("aaaaaaaa")
        assertTrue(!StoreRepair.run(d, "ids"))
        assertTrue("seed-aaaaaaaa.enc" in d.files)
        assertTrue(Journal.entries(d.journal).isEmpty())
    }

    /** Settings for the id still exist although the index lacks it: inconsistent, so left alone. */
    @Test fun inconsistentEntryIsLeftAlone() {
        val d = device(); d.addSeed("bbbbbbbb"); d.journal("bbbbbbbb"); d.prefs.map["bbbbbbbb.fp"] = "00"
        StoreRepair.run(d, "ids")
        assertTrue("seed-bbbbbbbb.enc" in d.files)
    }

    /** A record whose seed file is missing is not deleted by the repair. */
    @Test fun danglingRecordIsKept() {
        val d = device(); d.index("aaaaaaaa", "cccccccc")
        StoreRepair.run(d, "ids")
        assertEquals("aaaaaaaa,cccccccc", d.prefs.map["ids"])
    }

    /** A temp file that cannot be wiped, or unreadable storage, never stops the repair from returning. */
    @Test fun failuresAreHarmless() {
        val d = device(); d.files += "seed-aaaaaaaa.enc.tmp"; d.tmpThrows = true; d.addSeed("bbbbbbbb"); d.journal("bbbbbbbb")
        assertTrue(StoreRepair.run(d, "ids"))
        assertTrue("seed-bbbbbbbb.enc" !in d.files)
        val u = device(); u.addSeed("bbbbbbbb"); u.journal("bbbbbbbb"); u.unreadable = true
        assertTrue(!StoreRepair.run(u, "ids"))
        assertTrue("seed-bbbbbbbb.enc" in u.files)
    }

    /** The journal entry must be on disk before an operation starts. */
    @Test fun journalWriteFailureThrows() {
        val j = FakePrefs(1)
        try { Journal.add(j, Journal.Entry(Journal.Op.CREATE, "aaaaaaaa", "g1")); fail("no exception") } catch (_: StorageException) {}
        assertTrue(Journal.entries(j).isEmpty())
        val p = FakePrefs(1)
        try { Journal.generation(p, "ids"); fail("no exception") } catch (_: StorageException) {}
        assertTrue(p.map.isEmpty())
    }

    /**
     * BOTH-R2 (round 5): a create committed but its journal entry could not be cleared; later the index is lost and
     * a new wallet builds a new one. The stale entry belongs to the old index generation: the seed is kept.
     */
    @Test fun staleEntryAfterIndexRebuildKeepsSeed() {
        val d = FakeStorage(); d.addSeed("aaaaaaaa"); d.index("aaaaaaaa")
        val stale = Journal.Entry(Journal.Op.CREATE, "aaaaaaaa", Journal.generation(d.prefs, "ids"))
        Journal.add(d.journal, stale)                       // create committed, clearing the entry failed
        d.prefs.map.clear()                                 // the index is lost
        assertTrue(!StoreRepair.run(d, "ids"))              // first start: no index, seed kept
        assertTrue("seed-aaaaaaaa.enc" in d.files)
        d.addSeed("bbbbbbbb")                               // the user creates another wallet: a new index
        Journal.generation(d.prefs, "ids"); d.prefs.map["ids"] = "bbbbbbbb"; d.prefs.map["bbbbbbbb.name"] = "y"
        assertTrue(!StoreRepair.run(d, "ids"))              // restart
        assertTrue("seed-aaaaaaaa.enc" in d.files && "aaaaaaaa" in d.keys)
        assertTrue(Journal.entries(d.journal).isEmpty())
    }

    /** A DELETE entry against the current index whose id is still listed: the delete never committed. */
    @Test fun uncommittedDeleteKeepsWallet() {
        val d = device(); d.journal("aaaaaaaa", op = Journal.Op.DELETE)
        assertTrue(!StoreRepair.run(d, "ids"))
        assertTrue("seed-aaaaaaaa.enc" in d.files)
    }

    /** Entries that do not parse (an older format) never cause a wipe. */
    @Test fun unparsableEntryIsIgnored() {
        val d = device(); d.addSeed("bbbbbbbb"); d.journal.map["pending"] = mutableSetOf("bbbbbbbb")
        assertTrue(!StoreRepair.run(d, "ids"))
        assertTrue("seed-bbbbbbbb.enc" in d.files)
    }

    private fun oldRecord() = FakePrefs().apply { map["fp"] = "73c5da0a"; map["pubkeys"] = "00" }

    /** A failed migration write keeps the old record and leaves no half-migrated index in memory. */
    @Test fun failedMigrationKeepsOldRecord() {
        val prefs = FakePrefs(1); val old = oldRecord()
        StoreRepair.migrateLegacy(prefs, old, "ids", FakePrefs())
        assertTrue(prefs.map.isEmpty())
        assertEquals("73c5da0a", old.map["fp"])
        StoreRepair.migrateLegacy(prefs, old, "ids", FakePrefs())
        assertEquals("w0", prefs.map["ids"])
        assertTrue(old.map.isEmpty())
    }

    /** BOTH-R2 (round 4): a non-empty index without the legacy wallet gets it added; the old record is cleared only then. */
    @Test fun migrationAddsToExistingIndex() {
        val prefs = FakePrefs(); prefs.map["ids"] = "aaaaaaaa"; prefs.map["aaaaaaaa.name"] = "x"
        val old = oldRecord()
        StoreRepair.migrateLegacy(prefs, old, "ids", FakePrefs())
        assertEquals("w0,aaaaaaaa", prefs.map["ids"])
        assertEquals("73c5da0a", prefs.map["w0.fp"])
        assertTrue(old.map.isEmpty())
    }

    /** Already migrated (old record left by a failed clear): the index is not rewritten, the old record goes. */
    @Test fun migrationIsIdempotent() {
        val prefs = FakePrefs(); val old = oldRecord()
        StoreRepair.migrateLegacy(prefs, old, "ids", FakePrefs())
        val after = HashMap(prefs.map)
        val again = oldRecord()
        StoreRepair.migrateLegacy(prefs, again, "ids", FakePrefs())
        assertEquals(after, prefs.map)
        assertTrue(again.map.isEmpty())
    }

    /** BOTH-R2 (round 6): the very first create on an empty install is interrupted after the seed is written. */
    @Test fun firstCreateOnEmptyInstallIsRolledBack() {
        val d = FakeStorage()
        val entry = Journal.Entry(Journal.Op.CREATE, "aaaaaaaa", Journal.generation(d.prefs, "ids"))
        assertEquals("", d.prefs.map["ids"])                 // initialised, empty index: not a lost one
        Journal.add(d.journal, entry)
        d.addSeed("aaaaaaaa")                                 // killed before the index commit
        assertTrue(StoreRepair.run(d, "ids"))
        assertTrue(d.files.isEmpty() && d.keys.isEmpty())
        assertTrue(Journal.entries(d.journal).isEmpty())
    }

    /** An existing index keeps its wallet list when a generation is added to it. */
    @Test fun generationKeepsExistingIndex() {
        val d = device(); d.prefs.map.remove(Journal.GENERATION)
        Journal.generation(d.prefs, "ids")
        assertEquals("aaaaaaaa", d.prefs.map["ids"])
    }

    /**
     * BOTH-R2 (round 6): the old version 0.1 record survived (its clear failed) and a later delete of the legacy
     * wallet was interrupted after the index write. Migration must not bring w0 back; the delete is finished.
     */
    @Test fun legacyDeleteIsNotUndoneByMigration() {
        val d = FakeStorage()
        d.files += "seed.enc"; d.keys += "w0"
        val gen = Journal.generation(d.prefs, "ids")
        Journal.add(d.journal, Journal.Entry(Journal.Op.DELETE, "w0", gen))   // index already without w0
        val old = oldRecord()                                                 // left over from the migration
        StoreRepair.migrateLegacy(d.prefs, old, "ids", d.journal)
        assertEquals("", d.prefs.map["ids"])
        assertTrue(old.map.isEmpty())
        val legacy = object : RepairStorage by d { override fun wipe(id: String) { if (id == "w0") { d.files -= "seed.enc"; d.keys -= "w0" } } }
        assertTrue(StoreRepair.run(legacy, "ids"))
        assertTrue("seed.enc" !in d.files && "w0" !in d.keys)
    }

    /** A DELETE entry of another index generation does not stop the migration (the seed stays reachable). */
    @Test fun staleLegacyDeleteDoesNotBlockMigration() {
        val prefs = FakePrefs(); val journal = FakePrefs()
        Journal.generation(prefs, "ids")                              // a current, empty index of a new generation
        Journal.add(journal, Journal.Entry(Journal.Op.DELETE, "w0", "old-generation"))
        StoreRepair.migrateLegacy(prefs, oldRecord(), "ids", journal)
        assertEquals("w0", prefs.map["ids"])
    }

    /**
     * BOTH-R2 (round 7): clearing the version 0.1 record fails during the delete and again at the first restart.
     * The delete entry stays, so the migration keeps w0 out of the index; once the clear succeeds, the entry goes.
     */
    @Test fun legacyRecordClearFailureKeepsJournal() {
        val d = FakeStorage()
        d.files += "seed.enc"; d.keys += "w0"
        val gen = Journal.generation(d.prefs, "ids")
        Journal.add(d.journal, Journal.Entry(Journal.Op.DELETE, "w0", gen))   // index written without w0
        val clears = ArrayDeque(listOf(false, false, true))                  // delete path, restart 1, restart 2
        val legacy = object : RepairStorage by d {
            override fun wipe(id: String) { if (id == "w0") { d.files -= "seed.enc"; d.keys -= "w0" } }
            override fun finishDelete(id: String) = clears.removeFirst()
        }
        legacy.finishDelete("w0")                                             // the delete's own attempt failed
        repeat(2) { restart ->
            StoreRepair.migrateLegacy(d.prefs, oldRecord(), "ids", d.journal) // the old record is still on disk
            assertEquals("", d.prefs.map["ids"])
            StoreRepair.run(legacy, "ids")
            assertTrue("seed.enc" !in d.files)
            assertEquals(if (restart == 0) 1 else 0, Journal.entries(d.journal).size)
        }
        StoreRepair.migrateLegacy(d.prefs, FakePrefs(), "ids", d.journal)       // cleared at last: nothing to migrate
        assertEquals("", d.prefs.map["ids"])
    }

    /**
     * Round 8: the index has a generation but no "ids" field while a w0 delete is pending. Neither the migration nor
     * the repair can tell whether the delete committed: the old record, the entry and the seed all stay.
     */
    @Test fun incompleteIndexKeepsLegacyRecordAndSeed() {
        val d = FakeStorage()
        d.files += "seed.enc"; d.keys += "w0"
        val gen = Journal.generation(d.prefs, "ids")
        Journal.add(d.journal, Journal.Entry(Journal.Op.DELETE, "w0", gen))
        d.prefs.map.remove("ids")                                             // incomplete index
        val old = oldRecord()
        StoreRepair.migrateLegacy(d.prefs, old, "ids", d.journal)
        assertEquals("73c5da0a", old.map["fp"])
        assertTrue("ids" !in d.prefs.map)
        val legacy = object : RepairStorage by d { override fun wipe(id: String) = fail("wiped") }
        assertTrue(!StoreRepair.run(legacy, "ids"))
        assertEquals(1, Journal.entries(d.journal).size)
        assertTrue("seed.enc" in d.files)
    }

    /** The shared verdict, case by case. */
    @Test fun verdicts() {
        val d = device()
        val gen = d.prefs.map[Journal.GENERATION] as String
        fun v(id: String, g: String = gen) = StoreRepair.verdict(d.prefs, "ids", Journal.Entry(Journal.Op.DELETE, id, g))
        assertEquals(StoreRepair.Verdict.PRESENT, v("aaaaaaaa"))
        assertEquals(StoreRepair.Verdict.ABSENT, v("bbbbbbbb"))
        assertEquals(StoreRepair.Verdict.STALE, v("bbbbbbbb", "other"))
        d.prefs.map["bbbbbbbb.fp"] = "00"
        assertEquals(StoreRepair.Verdict.UNKNOWN, v("bbbbbbbb"))
        d.prefs.map.remove("ids")
        assertEquals(StoreRepair.Verdict.UNKNOWN, v("aaaaaaaa"))
    }
}
