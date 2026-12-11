package org.coldsol.signer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** In-app keyboard: space completes a unique prefix, letters no word continues with are refused. */
class WordCompletionTest {
    private val words = java.io.File("src/main/assets/bip39_english.txt").readLines().map { it.trim() }.filter { it.isNotEmpty() }

    @Test fun fourLettersAlwaysCompleteToTheirWord() {
        for (w in words) assertEquals(w, bip39.completion(w.take(4)))
    }

    @Test fun fullWordCompletesToItselfEvenWhenItIsAPrefixOfOthers() {
        assertEquals("act", bip39.completion("act")) // also action, actor, actress, actual
        for (w in words) assertEquals(w, bip39.completion(w))
    }

    @Test fun ambiguousOrDeadPrefixHasNoCompletion() {
        assertNull(bip39.completion(""))
        assertNull(bip39.completion("ab")) // abandon, ability, able, ...
        assertNull(bip39.completion("xq"))
    }

    @Test fun deadLettersAreRefused() {
        assertTrue(bip39.hasPrefix("aban"))
        assertFalse(bip39.hasPrefix("abq"))
        assertFalse(bip39.hasPrefix("x")) // no BIP39 English word starts with x
        assertFalse(bip39.hasPrefix("abandonx"))
    }
}
