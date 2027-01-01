package org.coldsol.signer

import org.coldsol.signer.vault.SeedStore
import org.coldsol.signer.vault.StoreRepair
import org.coldsol.signer.vault.WalletStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Damaged seed files, seed files without a record, default names. */
class StorageFixes20270102Test {
    @Test fun onlyTheExactSeedFileLayoutIsReadable() {
        val good = ByteArray(95).also { it[0] = 2; it[1] = 1; it[2] = 12 }
        fun with(i: Int, v: Int) = good.copyOf().also { it[i] = v.toByte() }
        assertTrue(SeedStore.wellFormed(good)); assertTrue(SeedStore.wellFormed(with(1, 0)))
        for (v in 0..255) if (v != 12) assertFalse("iv $v", SeedStore.wellFormed(with(2, v)))
        assertFalse(SeedStore.wellFormed(with(0, 1))); assertFalse(SeedStore.wellFormed(with(1, 2)))
        for (n in 0..200) if (n != 95) assertFalse("size $n", SeedStore.wellFormed(good.copyOf(n)))
    }

    @Test fun seedFilesWithoutARecordAreFound() {
        val files = listOf("seed-0000000a.enc", "seed-0000000b.enc", "seed-0000000c.enc", "seed-0000000d.enc.tmp", "other", "seed-x.enc")
        assertEquals(listOf("0000000c"), StoreRepair.unrecorded(files, listOf("0000000a"), listOf("0000000b")))
        assertEquals(listOf("0000000a", "0000000b", "0000000c"), StoreRepair.unrecorded(files, emptyList(), emptyList()))
    }

    @Test fun defaultNamesAreNotReused() {
        assertEquals("Wallet 1", WalletStore.freeName(1, emptyList()))
        assertEquals("Wallet 4", WalletStore.freeName(3, listOf("Wallet 2", "Wallet 3")))
        assertEquals("Wallet 2", WalletStore.freeName(2, listOf("Wallet 1", "savings")))
    }

    @Test fun theLegacyWalletIsFoundToo() {
        assertEquals(listOf("w0"), StoreRepair.unrecorded(listOf("seed.enc", "seed.enc.tmp"), emptyList(), emptyList()))
        assertEquals(emptyList<String>(), StoreRepair.unrecorded(listOf("seed.enc"), listOf("w0"), emptyList()))
        assertEquals(emptyList<String>(), StoreRepair.unrecorded(listOf("seed.enc"), emptyList(), listOf("w0")))
    }
}
