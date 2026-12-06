package org.coldsol.signer

import android.content.SharedPreferences
import org.coldsol.signer.vault.StorageException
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
}
