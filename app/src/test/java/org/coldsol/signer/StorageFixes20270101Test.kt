package org.coldsol.signer

import org.coldsol.signer.crypto.toHex
import org.coldsol.signer.vault.AccountDeriver
import org.coldsol.signer.vault.PathScheme
import org.coldsol.signer.vault.WalletStore
import org.coldsol.signer.vault.recordChecksum
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Storage hardening of 0.6.3. */
class StorageFixes20270101Test {
    @Test fun walletIdInUseIsNeverReused() {
        val ids = listOf("aaaaaaaa", "bbbbbbbb", "aaaaaaaa", "cccccccc").iterator()
        assertEquals("cccccccc", WalletStore.freshId({ ids.next() }) { it in setOf("aaaaaaaa", "bbbbbbbb") })
    }

    @Test fun checksumCoversEveryPartOfTheRecord() {
        val parts = listOf("0a0b0c0d", "73c5da0a", "keys")
        val sum = recordChecksum(*parts.toTypedArray())
        assertEquals(sum, recordChecksum(*parts.toTypedArray()))
        for (i in parts.indices) assertNotEquals(sum, recordChecksum(*parts.mapIndexed { j, p -> if (i == j) p.dropLast(1) + "f" else p }.toTypedArray()))
    }

    @Test fun damagedKeyRecordsAreRefused() {
        val s = PathScheme.BIP44_CHANGE
        val accounts = AccountDeriver.derive(ByteArray(64) { it.toByte() }, s, 2)
        val keys = accounts.map { it.publicKey.toHex() }
        assertEquals(accounts.map { it.address }, WalletStore.parseAccounts(s, keys.joinToString(","))!!.map { it.address })
        assertTrue(WalletStore.parseAccounts(s, "")!!.isEmpty()) // very old record: filled at the next signature
        for (bad in listOf(keys[0].drop(2), keys[0] + "00", "zz" + keys[0].drop(2), keys[0].drop(1)))
            assertEquals(null, WalletStore.parseAccounts(s, "${keys[1]},$bad"))
    }
}
