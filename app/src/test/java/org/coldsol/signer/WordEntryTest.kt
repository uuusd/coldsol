package org.coldsol.signer

import org.coldsol.signer.crypto.Bip39
import org.coldsol.signer.ui.Shift
import org.coldsol.signer.ui.WordEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WordEntryTest {
    private val bip39 = Bip39(File("src/main/assets/bip39_english.txt").readLines().map { it.trim() }.filter { it.isNotEmpty() })
    private fun WordEntry.keys(s: String) = s.fold(this) { e, c -> if (c == ' ') e.space() else e.type(c) }
    private fun typed(s: String) = WordEntry(bip39).keys(s)

    @Test fun spaceCompletesFromTheLatestLetters() {
        // 0.x bug: space right after the fourth letter completed from the three on screen, giving "aabandon".
        assertEquals(listOf("abandon", ""), typed("aban ").words)
        assertEquals(List(11) { "abandon" } + "about", typed("aban ".repeat(11) + "abou ").entered)
        assertEquals(listOf("act"), typed("act ").entered) // a word that also starts others
    }

    @Test fun spaceDoesNothingUntilTheWordIsCertain() {
        for (s in listOf("", "a", "ab", "abs")) assertEquals(listOf(s), typed("$s  ").words)
        assertEquals(listOf("ab"), typed("abq").words) // no word continues that way
    }

    @Test fun aWordInTheMiddleIsCorrectedAlone() {
        val e = typed("aban zoo acti ")
        val fixed = e.select(1).run { backspace(false).backspace(true).backspace(true) }.also { assertEquals("", it.current) }
        // Holding the key stops at the empty slot, whatever is around it.
        assertEquals(listOf("abandon", "", "action", ""), (1..50).fold(fixed) { x, _ -> x.backspace(true) }.words)
        val done = fixed.keys("zebr ")
        assertEquals(listOf("abandon", "zebra", "action"), done.entered)
        assertEquals(3, done.at) // back to where typing goes on
        // A new press on the empty slot removes a word that was typed too often.
        val removed = fixed.backspace(false)
        assertEquals(listOf("abandon", "action"), removed.entered); assertEquals(2, removed.at)
    }

    @Test fun holdingBackspaceAtTheEndClearsEverything() {
        val e = typed("aban zoo act")
        assertEquals(listOf("abandon", "zoo", "ac"), e.backspace(true).words)
        val empty = (1..40).fold(e) { x, _ -> x.backspace(true) }
        assertEquals(listOf(""), empty.words); assertEquals(0, empty.at); assertTrue(empty.entered.isEmpty())
    }

    @Test fun unfinishedWordsAreReportedByPosition() {
        val e = typed("aban zoo acti ").select(1).backspace(false)
        assertTrue(e.broken.isEmpty()); assertFalse(e.allWords) // being typed: no complaint, but not ready either
        val left = e.select(3)
        assertEquals(listOf(1), left.broken); assertFalse(left.allWords)
        assertEquals(1, left.keys("zebr ").at) // the unfinished one comes next
    }

    @Test fun neverMoreThan24Words() {
        val full = typed("aban ".repeat(24))
        assertEquals(24, full.words.size); assertEquals(24, full.entered.size); assertEquals(23, full.at)
        assertEquals(full.words, full.keys(" zoo ").words)
        val fixed = full.select(2).run { (1..7).fold(this) { x, _ -> x.backspace(true) } }.keys("zoo ")
        assertEquals(24, fixed.words.size); assertEquals("zoo", fixed.words[2]); assertTrue(fixed.allWords)
        assertEquals(full.at, full.select(24).at) // no such slot
    }

    @Test fun shiftIsForOneLetterUnlessDoubleTapped() {
        assertEquals(Shift.ONCE, Shift.OFF.tapped(10_000)); assertEquals(Shift.OFF, Shift.ONCE.afterLetter())
        assertEquals(Shift.LOCKED, Shift.ONCE.tapped(200)); assertEquals(Shift.LOCKED, Shift.LOCKED.afterLetter())
        assertEquals(Shift.OFF, Shift.ONCE.tapped(1_000)); assertEquals(Shift.OFF, Shift.LOCKED.tapped(200))
        assertEquals(Shift.OFF, Shift.OFF.afterLetter())
        assertEquals(Shift.ONCE, Shift.OFF.tapped(100)) // off, then on again quickly: one letter
    }
}
