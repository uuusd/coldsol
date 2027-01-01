package org.coldsol.signer

import org.coldsol.signer.crypto.Bip39
import org.coldsol.signer.ui.KEYBOARD_CHARS
import org.coldsol.signer.ui.MAX_PASSPHRASE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** BOTH-R1: existing BIP39 passphrases derive exactly as before (expected seeds computed independently, NFKD). */
class PassphraseTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun check(pass: String, expected: String) = assertEquals(pass.take(20), expected, hex(Bip39.toSeed(ABANDON, pass)))

    @Test fun vectors() {
        check("TREZOR", "c55257c360c07c72029aebc1b53c05ed0362ada38ead3e3e9efa3708e53495531f09a6987599d18264c1e1c92f2cf141630c7a3c4ab7c81b2f001698e7463b04")
        check("\u5bc6\u7801 \u00fcn\u00efc\u00f6d\u00e9 \u334d\u30ac\u30d0\u30f4\u30a1", "a3eb32d34c58cc21ec72d9988ed615a43a1860b91f169567a10ae6e0f1d98d1a00b8a882b4c8272976899fcaf1479f42cab445ff27d695a0ce2d203e85037aec")
        check((0x20 until 0x7f).map { it.toChar() }.joinToString(""), "4b52e258972ebe290856032980d703963ff704625ff09209a79ce987eefd1e61d420f52da543ffb3df9acda585a8e909e30fcf8652070da0666d6ef5d035cfac")
        check("  two  spaces  ", "7fa834d8fd8acc0702404ca3187d2cbdaac3a3433540feb02e185ee985f98bf8584651ab59946fcb979749066bf8b8fded278ce9a6cb3826cffbc843495a89e7")
        check("Ab1!".repeat(256), "71a107b964730458553cdd2feb891127c0c7ff58bc618eb55a7f85daef57e8190532ae805336facd52e095d48769a1c4b31eacd6c9c6e7e96f78468641aea488")
    }

    /** The in-app keyboard types every printable ASCII character, '|' included, and the limit is not below the vectors. */
    @Test fun keyboardCoversPrintableAscii() {
        val missing = (0x20 until 0x7f).map { it.toChar() }.filter { it !in KEYBOARD_CHARS }
        assertTrue("missing: $missing", missing.isEmpty())
        assertTrue(MAX_PASSPHRASE >= 1024)
    }
}
