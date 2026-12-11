package org.coldsol.signer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
 * printable ASCII. [onSpace] null hides the space key. [enabled] greys out keys that cannot be typed now.
 */
@Composable
fun ColumnScope.InAppKeyboard(
    letters: Boolean,
    onChar: (Char) -> Unit,
    onBackspace: () -> Unit,
    onSpace: (() -> Unit)?,
    onDone: (() -> Unit)? = null,
    enabled: (Char) -> Boolean = { true },
    spaceLabel: String = "空格",
) {
    var shift by remember { mutableStateOf(false) }
    var symbols by remember { mutableStateOf(false) }
    val rows = (if (symbols && !letters) SYMBOL_ROWS else LETTER_ROWS).split('\n')
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val widest = rows.maxOf { it.length }
        rows.forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                // Shorter rows are centred with keys the same width as on the widest row.
                val side = (widest - row.length) / 2f
                if (side > 0) Spacer(Modifier.weight(side))
                row.forEach { c ->
                    val ch = if (shift && !symbols) c.uppercaseChar() else c
                    Key(ch.toString(), Modifier.weight(1f), enabled = enabled(ch)) { onChar(ch) }
                }
                if (side > 0) Spacer(Modifier.weight(side))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (!letters) {
                Key(if (symbols) "ABC" else "?123", Modifier.weight(1.5f)) { symbols = !symbols; shift = false }
                if (!symbols) Key(if (shift) "⇧ 大写" else "⇧", Modifier.weight(1.5f), highlight = shift) { shift = !shift }
            }
            if (onSpace != null) Key(spaceLabel, Modifier.weight(4f)) { onSpace() }
            Key("⌫ 删除", Modifier.weight(2f)) { onBackspace() }
            if (onDone != null) Key("完成", Modifier.weight(1.5f), highlight = true) { onDone() }
        }
    }
}

@Composable
private fun RowScope.Key(
    text: String,
    modifier: Modifier,
    highlight: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .heightIn(min = 46.dp)
            .background(
                if (highlight) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                RoundedCornerShape(6.dp),
            )
            .clickable(enabled = enabled, onClick = onClick)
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
