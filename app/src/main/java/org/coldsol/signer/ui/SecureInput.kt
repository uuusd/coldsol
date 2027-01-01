package org.coldsol.signer.ui

import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * Secrets (recovery words, the BIP39 passphrase) are typed on this in-app keyboard, never through the system input
 * method: whatever keyboard app is installed never sees them, so it cannot learn, sync or leak them.
 */

/** A read-only box showing a secret being typed on the in-app keyboard; tap to make it the active field. */
@Composable
fun SecretBox(
    label: String,
    value: String,
    active: Boolean,
    onClick: () -> Unit,
    masked: Boolean = false,
    minLines: Int = 1,
) {
    val border = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    Column(
        Modifier.fillMaxWidth()
            .secret("$label (content hidden)")
            .border(if (active) 2.dp else 1.dp, border, RoundedCornerShape(4.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(label, fontSize = 12.sp, color = border)
        val shown = if (masked) "•".repeat(value.length) else value
        Text(
            shown + if (active) "▏" else "",
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodyLarge,
            minLines = minLines,
        )
    }
}

private const val LETTER_ROWS = "qwertyuiop\nasdfghjkl\nzxcvbnm"
private const val SYMBOL_ROWS = "1234567890\n-/:;()$&@\"\n.,?!'#%*+=|\n_\\[]{}<>^~`"

/** Every character the full keyboard can type (with shift and space): all of printable ASCII. */
internal val KEYBOARD_CHARS: Set<Char> =
    (LETTER_ROWS + LETTER_ROWS.uppercase() + SYMBOL_ROWS).filter { it != '\n' }.toSet() + ' '

/** BIP39 sets no limit; past this the passphrase is refused with an error, never cut short. */
const val MAX_PASSPHRASE = 1024

/**
 * The in-app keyboard. [letters] = lowercase a–z only (recovery words); otherwise shift and a symbols page cover
 * printable ASCII. [enabled] greys out keys that cannot be typed now, [spaceEnabled] does so for space. All of these
 * are asked again when a key is tapped, so they must read the current state: the screen may be a tap behind.
 * [onBackspace] is told whether it comes from holding the key.
 */
@Composable
fun ColumnScope.InAppKeyboard(
    letters: Boolean,
    onChar: (Char) -> Unit,
    onBackspace: (repeated: Boolean) -> Unit,
    onSpace: () -> Unit,
    onDone: (() -> Unit)? = null,
    enabled: (Char) -> Boolean = { true },
    spaceEnabled: () -> Boolean = { true },
    spaceLabel: String = "space",
) {
    var shift by remember { mutableStateOf(Shift.OFF) }
    var shiftTapped by remember { mutableLongStateOf(0L) }
    var symbols by remember { mutableStateOf(false) }
    val rows = (if (symbols && !letters) SYMBOL_ROWS else LETTER_ROWS).split('\n')
    fun shifted(c: Char) = if (shift == Shift.OFF) c else c.uppercaseChar()
    Column(
        Modifier.fillMaxWidth().secret("In-app keyboard").background(MaterialTheme.colorScheme.surfaceVariant).padding(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val widest = rows.maxOf { it.length }
        rows.forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                // Shorter rows are centred with keys the same width as on the widest row.
                val side = (widest - row.length) / 2f
                if (side > 0) Spacer(Modifier.weight(side))
                row.forEach { c ->
                    Key(shifted(c).toString(), Modifier.weight(1f), enabled = { enabled(shifted(c)) }) {
                        onChar(shifted(c))
                        if (c.isLetter()) shift = shift.afterLetter()
                    }
                }
                if (side > 0) Spacer(Modifier.weight(side))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (!letters) {
                Key(if (symbols) "ABC" else "?123", Modifier.weight(1.5f)) { symbols = !symbols; shift = Shift.OFF }
                if (!symbols) Key(if (shift == Shift.LOCKED) "⇧ lock" else "⇧", Modifier.weight(1.5f), highlight = shift != Shift.OFF) {
                    val now = SystemClock.uptimeMillis()
                    shift = shift.tapped(now - shiftTapped)
                    shiftTapped = now
                }
            }
            Key(spaceLabel, Modifier.weight(4f), enabled = spaceEnabled) { onSpace() }
            BackspaceKey(Modifier.weight(2f), onBackspace)
            if (onDone != null) Key("Done", Modifier.weight(1.5f), highlight = true) { onDone() }
        }
    }
}

/** Words offered above the keyboard; scrolls sideways when they do not fit. */
@Composable
fun SuggestionRow(words: List<String>, onPick: (String) -> Unit) {
    if (words.isEmpty()) return
    val scroll = remember(words) { ScrollState(0) }
    Row(
        Modifier.secret("Suggested words").horizontalScroll(scroll).padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        words.forEach { w -> OutlinedButton(onClick = { onPick(w) }, contentPadding = PaddingValues(horizontal = 14.dp)) { Text(w, maxLines = 1) } }
    }
}

/** The recovery words typed so far, numbered like the paper backup; tap one to correct it. */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun WordGrid(label: String, entry: WordEntry, onSelect: (Int) -> Unit) {
    val activeInView = remember { BringIntoViewRequester() }
    LaunchedEffect(entry.at, entry.words.size) { activeInView.bringIntoView() }
    val broken = entry.broken
    Column(
        Modifier.fillMaxWidth()
            .secret("$label (content hidden)")
            .border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(4.dp))
            .padding(horizontal = 10.dp, vertical = 10.dp),
    ) {
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 6.dp))
        FlowRow {
            entry.words.forEachIndexed { i, w ->
                val active = i == entry.at
                val color = when { active -> MaterialTheme.colorScheme.primary; i in broken -> DangerColor; else -> LocalContentColor.current }
                Text(
                    "${i + 1}. " + w + if (active) "▏" else if (w.isEmpty()) "_" else "",
                    fontFamily = FontFamily.Monospace, fontSize = 15.sp, color = color, maxLines = 1,
                    modifier = Modifier.widthIn(min = 112.dp)
                        .then(if (active) Modifier.bringIntoViewRequester(activeInView) else Modifier)
                        .background(if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else Color.Transparent, RoundedCornerShape(6.dp))
                        .clickable { onSelect(i) }
                        .padding(horizontal = 6.dp, vertical = 7.dp),
                )
            }
        }
    }
}

/** The short tick of a keyboard key; does nothing when touch feedback is off in the system settings. */
private fun View.keyTick() { performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }

/** A greyed key still receives taps: whether it can be typed is decided by [enabled] at that moment. */
@Composable
private fun RowScope.Key(
    text: String,
    modifier: Modifier,
    highlight: Boolean = false,
    enabled: () -> Boolean = { true },
    onClick: () -> Unit,
) {
    val view = LocalView.current
    val on = enabled()
    KeyFace(
        text, highlight, on,
        modifier.clickable(remember { MutableInteractionSource() }, if (on) LocalIndication.current else null) {
            if (enabled()) { view.keyTick(); onClick() }
        },
    )
}

/** Deletes at once when pressed, then keeps deleting while held. */
@Composable
private fun RowScope.BackspaceKey(modifier: Modifier, onBackspace: (repeated: Boolean) -> Unit) {
    val view = LocalView.current
    val action by rememberUpdatedState(onBackspace)
    var held by remember { mutableStateOf(false) }
    KeyFace("⌫ Delete", held, true, modifier.pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown()
            held = true
            try {
                view.keyTick(); action(false)
                var pause = 450L
                // Ends when the finger lifts or slides off the key.
                while (withTimeoutOrNull(pause) { waitForUpOrCancellation(); true } == null) { action(true); pause = 70L }
            } finally { held = false }
        }
    })
}

@Composable
private fun KeyFace(text: String, highlight: Boolean, enabled: Boolean, modifier: Modifier) {
    Box(
        modifier
            .heightIn(min = 46.dp)
            .background(
                if (highlight) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                RoundedCornerShape(6.dp),
            )
            .padding(horizontal = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            fontSize = if (text.length == 1) 18.sp else 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            color = if (enabled) LocalContentColor.current else LocalContentColor.current.copy(alpha = 0.25f),
        )
    }
}
