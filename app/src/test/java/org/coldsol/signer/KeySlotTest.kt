package org.coldsol.signer

import org.coldsol.signer.vault.SeedStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

/** Re-keying must never delete the key that still protects the seed. */
class KeySlotTest {
    @Test fun aNewKeyTakesTheOtherSlot() {
        assertEquals(1, SeedStore.unusedSlot { 0 })
        assertEquals(0, SeedStore.unusedSlot { 1 })
    }

    @Test fun aMissingOrDamagedFileProtectsNothing() {
        assertEquals(0, SeedStore.unusedSlot { throw SeedStore.UnavailableException("damaged") })
    }

    @Test fun aReadErrorStopsInsteadOfGuessing() {
        assertThrows(IOException::class.java) { SeedStore.unusedSlot { throw IOException("read failed") } }
        assertThrows(SecurityException::class.java) { SeedStore.unusedSlot { throw SecurityException("denied") } }
    }
}
