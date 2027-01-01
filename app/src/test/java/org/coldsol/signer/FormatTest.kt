package org.coldsol.signer

import androidx.compose.ui.graphics.Color
import org.coldsol.signer.ui.formatAddresses
import org.junit.Assert.assertEquals
import org.junit.Test

class FormatTest {
    @Test fun groupsAddressesOnly() {
        val s = formatAddresses("HAgk14JpMQLgt6rVgv7cBQFJWFto5Dqxi472uT3DKpqk (this wallet Account 1)", Color.Red)
        assertEquals("HAgk 14Jp MQLg t6rV gv7c BQFJ WFto 5Dqx i472 uT3D Kpqk (this wallet Account 1)", s.text)
        assertEquals(2, s.spanStyles.size)
        assertEquals("1.234 SOL", formatAddresses("1.234 SOL", Color.Red).text)
        assertEquals("USDC  EPjF Wdd5 Aufq SSqe M2qN 1xzy bapC 8G4w EGGk ZwyT Dt1v",
            formatAddresses("USDC  EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v", Color.Red).text)
    }
}
