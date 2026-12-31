package org.coldsol.signer.ui

import org.coldsol.signer.crypto.Bip39

/**
 * The recovery words being typed: numbered slots, one of them ([at]) active. Immutable, and every key press is applied
 * to the latest value, never to what the screen last showed: two quick taps can arrive before the screen is redrawn.
 */
class WordEntry(private val bip39: Bip39, val words: List<String> = listOf(""), val at: Int = 0) {
    val current: String get() = words[at]

    /** What has been entered: every slot except an empty last one, which only waits for the next word. */
    val entered: List<String> get() = if (words.last().isEmpty()) words.dropLast(1) else words

    /** Slots left unfinished: neither the active one nor a word of the list. */
    val broken: List<Int> get() = entered.indices.filter { it != at && !bip39.isWord(words[it]) }

    val allWords: Boolean get() = entered.all { bip39.isWord(it) }

    fun accepts(c: Char): Boolean = bip39.hasPrefix(current + c)
    fun type(c: Char): WordEntry = if (accepts(c)) with(current + c) else this

    /** Space: finishes the word when the letters stand for exactly one, otherwise does nothing. */
    fun space(): WordEntry = bip39.completion(current)?.let(::choose) ?: this

    /** Puts [word] in the active slot and moves on: to the first unfinished slot, else to a new one at the end. */
    fun choose(word: String): WordEntry {
        val next = with(word).words
        val open = next.indexOfFirst { !bip39.isWord(it) }
        return when {
            open >= 0 -> WordEntry(bip39, next, open)
            next.size < MAX_WORDS -> WordEntry(bip39, next + "", next.size)
            else -> WordEntry(bip39, next, at)
        }
    }

    fun select(i: Int): WordEntry = if (i in words.indices) WordEntry(bip39, words, i) else this

    /**
     * Deletes a letter. On an empty last slot it steps back into the word before; on an empty slot in the middle it
     * removes that slot, but only on a new press: holding the key ([repeated]) never runs on into other words there.
     */
    fun backspace(repeated: Boolean): WordEntry = when {
        current.isNotEmpty() -> with(current.dropLast(1))
        at == words.lastIndex -> if (at == 0) this else WordEntry(bip39, words.dropLast(1), at - 1)
        repeated -> this
        else -> WordEntry(bip39, words.filterIndexed { i, _ -> i != at }, words.lastIndex - 1)
    }

    private fun with(word: String) = WordEntry(bip39, words.mapIndexed { i, w -> if (i == at) word else w }, at)

    companion object { const val MAX_WORDS = 24 }
}

/** Shift applies to one letter; a quick second tap locks it. */
enum class Shift {
    OFF, ONCE, LOCKED;

    fun tapped(millisSinceLastTap: Long): Shift = when (this) {
        OFF -> ONCE
        ONCE -> if (millisSinceLastTap <= DOUBLE_TAP_MS) LOCKED else OFF
        LOCKED -> OFF
    }

    fun afterLetter(): Shift = if (this == ONCE) OFF else this

    companion object { const val DOUBLE_TAP_MS = 400L }
}
