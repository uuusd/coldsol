package org.coldsol.signer

import android.content.SharedPreferences
import org.coldsol.signer.vault.StorageException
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
        p.map["ids"] = "aaaaaaaa"; p.map["aaaaaaaa.name"] = "钱包 1"; p.map["aaaaaaaa.pin_only"] = false
        val before = HashMap(p.map)
        p.failCommits = 1
        try {
            p.commitOrRestore { putString("ids", "aaaaaaaa,bbbbbbbb").putString("bbbbbbbb.name", "x").putBoolean("aaaaaaaa.pin_only", true).remove("aaaaaaaa.name") }
            fail("no exception")
        } catch (_: StorageException) {}
        assertEquals(before, p.map)
        p.commitOrRestore { putString("aaaaaaaa.name", "新") }
        assertEquals("新", p.map["aaaaaaaa.name"])
    }

    @Test fun repairPlan() {
        // aaaaaaaa fine; bbbbbbbb indexed but seed gone; cccccccc seed/key left by an interrupted create or delete.
        val plan = StoreRepair.plan(listOf("aaaaaaaa", "bbbbbbbb"), setOf("aaaaaaaa"), setOf("aaaaaaaa", "bbbbbbbb", "cccccccc"))
        assertEquals(setOf("bbbbbbbb"), plan.dropRecords)
        assertEquals(setOf("bbbbbbbb", "cccccccc"), plan.wipeIds)
        val clean = StoreRepair.plan(listOf("aaaaaaaa"), setOf("aaaaaaaa"), setOf("aaaaaaaa"))
        assertTrue(clean.dropRecords.isEmpty() && clean.wipeIds.isEmpty())
    }

    @Test fun legacyNamesNeverMatch() {
        assertTrue(StoreRepair.SEED_FILE.matches("seed-0123abcd.enc"))
        assertTrue(StoreRepair.SEED_FILE.matches("seed-0123abcd.enc.tmp"))
        assertTrue(!StoreRepair.SEED_FILE.matches("seed.enc"))
        assertTrue(StoreRepair.KEY_ALIAS.matches("coldsol-0123abcd-key-1"))
        assertTrue(!StoreRepair.KEY_ALIAS.matches("coldsol-seed-key-0"))
        assertEquals(setOf("0123abcd"), StoreRepair.idsInSettings(setOf("ids", "0123abcd.name", "w0.name", "w0.legacy")))
        // The legacy wallet "w0" is dropped when its seed is gone, but its legacy file is never wiped by id.
        assertEquals(setOf("w0"), StoreRepair.plan(listOf("w0"), emptySet(), emptySet()).dropRecords)
        assertTrue(StoreRepair.plan(listOf("w0"), emptySet(), emptySet()).wipeIds.isEmpty())
    }

    /** A device: seed files and key aliases by id; wiping removes them; any step can be made to throw. */
    private class FakeStorage(override val prefs: FakePrefs) : RepairStorage {
        val files = mutableSetOf<String>()
        val aliases = mutableSetOf<String>()
        var tmpThrows = false
        var legacyFile = false
        var legacyUnmigrated = false
        override fun seedFiles() = files.toList()
        override fun keyAliases() = aliases.toList()
        override fun hasSeed(id: String) = "seed-$id.enc" in files || (id == "w0" && legacyFile)
        override fun wipe(id: String) { files.removeAll { it.startsWith("seed-$id.") }; aliases.removeAll { it.startsWith("coldsol-$id-") } }
        override fun wipeTemp(name: String) { if (tmpThrows) throw java.io.IOException("disk"); files -= name }
        override fun legacyPresent() = legacyFile
        override fun legacyUnmigrated() = legacyUnmigrated
        override fun wipeLegacy() { legacyFile = false }
        fun addWallet(id: String) { files += "seed-$id.enc"; aliases += "coldsol-$id-key-0" }
    }

    private fun device(): FakeStorage {
        val d = FakeStorage(FakePrefs())
        d.addWallet("aaaaaaaa"); d.prefs.map["ids"] = "aaaaaaaa"; d.prefs.map["aaaaaaaa.name"] = "钱包 1"
        return d
    }

    /** Process killed after a create wrote the seed but before the index: the seed and key are wiped. */
    @Test fun interruptedCreateIsWiped() {
        val d = device(); d.addWallet("bbbbbbbb"); d.prefs.map["bbbbbbbb.name"] = "x"
        assertTrue(StoreRepair.run(d, "ids"))
        assertEquals(setOf("seed-aaaaaaaa.enc"), d.files)
        assertEquals(setOf("coldsol-aaaaaaaa-key-0"), d.aliases)
        assertEquals(setOf("ids", "aaaaaaaa.name"), d.prefs.map.keys)
    }

    /** Process killed after a delete removed the index but before wiping: the next start finishes the delete. */
    @Test fun interruptedDeleteIsFinished() {
        val d = device(); d.addWallet("bbbbbbbb")
        StoreRepair.run(d, "ids")
        assertTrue("seed-bbbbbbbb.enc" !in d.files && "coldsol-bbbbbbbb-key-0" !in d.aliases)
    }

    /** A record whose seed is gone is dropped; the wallet that is fine stays. */
    @Test fun danglingRecordIsDropped() {
        val d = device(); d.prefs.map["ids"] = "aaaaaaaa,cccccccc"; d.prefs.map["cccccccc.name"] = "y"
        StoreRepair.run(d, "ids")
        assertEquals("aaaaaaaa", d.prefs.map["ids"])
        assertTrue("cccccccc.name" !in d.prefs.map)
    }

    /** The index write fails: nothing is wiped, memory is as before, and the next start retries. */
    @Test fun failedRepairWriteWipesNothing() {
        val d = device(); d.addWallet("bbbbbbbb"); d.prefs.map["ids"] = "aaaaaaaa,cccccccc"
        val before = HashMap(d.prefs.map)
        d.prefs.failCommits = 1
        assertTrue(!StoreRepair.run(d, "ids"))
        assertEquals(before, d.prefs.map)
        assertTrue("seed-bbbbbbbb.enc" in d.files)
        assertTrue(StoreRepair.run(d, "ids"))
        assertTrue("seed-bbbbbbbb.enc" !in d.files)
    }

    /** A temp file that cannot be wiped does not stop the repair (or the wallet list from opening). */
    @Test fun tempCleanupFailureIsHarmless() {
        val d = device(); d.files += "seed-aaaaaaaa.enc.tmp"; d.addWallet("bbbbbbbb"); d.tmpThrows = true
        assertTrue(StoreRepair.run(d, "ids"))
        assertTrue("seed-bbbbbbbb.enc" !in d.files)
        assertEquals("aaaaaaaa", d.prefs.map["ids"])
    }

    /** Unreadable storage: nothing at all is changed. */
    @Test fun unreadableStorageChangesNothing() {
        val d = object : RepairStorage by device() { override fun seedFiles(): List<String>? = null; override fun wipe(id: String) = fail("wiped") }
        assertTrue(!StoreRepair.run(d, "ids"))
    }

    /** Legacy wallet deleted but the process died before its seed was wiped: finished at the next start. */
    @Test fun interruptedLegacyDeleteIsFinished() {
        val d = device(); d.legacyFile = true
        StoreRepair.run(d, "ids")
        assertTrue(!d.legacyFile)
    }

    /** The legacy seed is never wiped while a record or the unmigrated old record still uses it. */
    @Test fun legacySeedInUseIsKept() {
        val inUse = device(); inUse.legacyFile = true
        inUse.prefs.map["ids"] = "aaaaaaaa,w0"; inUse.prefs.map["w0.legacy"] = true
        StoreRepair.run(inUse, "ids")
        assertTrue(inUse.legacyFile)
        assertEquals("aaaaaaaa,w0", inUse.prefs.map["ids"])
        val pending = device(); pending.legacyFile = true; pending.legacyUnmigrated = true
        StoreRepair.run(pending, "ids")
        assertTrue(pending.legacyFile)
    }

    /** A failed migration write keeps the old record and leaves no half-migrated index in memory. */
    @Test fun failedMigrationKeepsOldRecord() {
        val prefs = FakePrefs(); val old = FakePrefs()
        old.map["fp"] = "73c5da0a"; old.map["pubkeys"] = "00"
        prefs.failCommits = 1
        StoreRepair.migrateLegacy(prefs, old, "ids")
        assertTrue(prefs.map.isEmpty())
        assertEquals("73c5da0a", old.map["fp"])
        StoreRepair.migrateLegacy(prefs, old, "ids")
        assertEquals("w0", prefs.map["ids"])
        assertEquals(true, prefs.map["w0.legacy"])
        assertTrue(old.map.isEmpty())
    }
}
