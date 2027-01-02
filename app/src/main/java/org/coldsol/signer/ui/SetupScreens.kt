package org.coldsol.signer.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.security.SecureRandom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.coldsol.signer.crypto.Bip39
import org.coldsol.signer.solana.Risk
import org.coldsol.signer.vault.AccountDeriver
import org.coldsol.signer.vault.PathScheme

@Composable
fun WelcomeScreen(onImport: () -> Unit, onGenerate: () -> Unit, onBack: (() -> Unit)? = null) {
    Page(if (onBack == null) "ColdSol offline signer" else "Add wallet", onBack) {
        Text("This is a Solana cold-wallet signer that never goes online. It has no network permission. Private keys stay on this device, encrypted with a key in the system keystore (StrongBox secure element if available, otherwise TEE; the wallet page shows the actual level).")
        Text("Solflare on your online phone treats it as a Keystone hardware wallet: pair and create transactions by QR code, then review and sign them here.")
        Button(onClick = onImport, modifier = Modifier.fillMaxWidth()) { Text("Import recovery words") }
        OutlinedButton(onClick = onGenerate, modifier = Modifier.fillMaxWidth()) { Text("Generate recovery words (24)") }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ImportScreen(bip39: Bip39, onBack: () -> Unit, onNext: (List<String>) -> Unit) {
    // Typed on the in-app keyboard only (see SecureInput.kt): the system input method never sees the words.
    // Key handlers use `entry` itself, not values computed below: those may be a tap behind.
    var entry by remember { mutableStateOf(WordEntry(bip39)) }
    val words = entry.entered
    // Don't complain about the word that is still being typed.
    val complete = words.size in Bip39.VALID_LENGTHS && entry.allWords
    val error = if (complete) bip39.validate(words) else null
    val ready = complete && error == null
    val completion = bip39.completion(entry.current)
    Page("Import recovery words", onBack, bottomBar = {
        SuggestionRow(bip39.suggestions(entry.current).filter { it != entry.current }) { entry = entry.choose(it) }
        // Space turns a prefix that only one word starts with into that word; a letter no word continues with is greyed.
        InAppKeyboard(
            letters = true,
            onChar = { entry = entry.type(it) },
            onBackspace = { entry = entry.backspace(it) },
            onSpace = { entry = entry.space() },
            enabled = { entry.accepts(it) },
            spaceEnabled = { bip39.completion(entry.current) != null },
            spaceLabel = if (completion != null && completion != entry.current) "space: complete" else "space",
        )
    }) {
        Text("Enter your 12 or 24 English words in order, separated by spaces. After the first 4 letters of a word, the space key completes it.")
        Label("If the wallet has a BIP39 passphrase (the “25th word”), you must enter exactly the same one in the next step. Otherwise you get a different wallet.")
        WordGrid("Recovery words (tap a word to change it)", entry) { entry = entry.select(it) }
        Label("${words.size} word(s) entered · use the in-app keyboard below; the system keyboard is not involved")
        if (entry.broken.isNotEmpty()) Banner(Risk.WARN, "Word ${entry.broken.joinToString(", ") { "${it + 1}" }} is incomplete; tap it to change it")
        if (error != null) Box(Modifier.secret("Invalid recovery words")) { Banner(Risk.DANGER, error) }
        val nextInView = remember { BringIntoViewRequester() }
        LaunchedEffect(ready) { if (ready) nextInView.bringIntoView() }
        Button(
            onClick = { onNext(words); entry = WordEntry(bip39) },
            enabled = ready,
            modifier = Modifier.fillMaxWidth().bringIntoViewRequester(nextInView),
        ) { Text("Next") }
    }
}

@Composable
fun GenerateScreen(bip39: Bip39, onBack: () -> Unit, onNext: (List<String>) -> Unit) {
    val words = remember { bip39.generate() }
    var verifying by remember { mutableStateOf(false) }
    val checks = remember { (0 until 24).shuffled(SecureRandom()).take(3).sorted() }
    val answers = remember { mutableStateOf(List(3) { "" }) }
    var written by remember { mutableStateOf(false) }
    var activeCheck by remember { mutableStateOf(0) }
    fun edit(f: (String) -> String) { answers.value = answers.value.toMutableList().also { it[activeCheck] = f(it[activeCheck]).take(8) } }
    val checkSugg = bip39.suggestions(answers.value[activeCheck]).filter { it != answers.value[activeCheck] }

    Page(if (verifying) "Verify backup" else "Write down the recovery words", onBack, bottomBar = {
        if (verifying) {
            fun finish(word: String) { edit { word }; if (activeCheck < 2) activeCheck++ }
            SuggestionRow(checkSugg) { finish(it) }
            // As above: handlers read the current answer, which may be a tap ahead of the screen.
            fun typed() = answers.value[activeCheck]
            val completion = bip39.completion(typed())
            InAppKeyboard(
                letters = true,
                onChar = { c -> if (bip39.hasPrefix(typed() + c)) edit { it + c } },
                onBackspace = { edit { it.dropLast(1) } },
                onSpace = { bip39.completion(typed())?.let { finish(it) } },
                enabled = { c -> bip39.hasPrefix(typed() + c) },
                spaceEnabled = { bip39.completion(typed()) != null },
                spaceLabel = if (completion != null && completion != typed()) "space: complete" else "space",
            )
        }
    }) {
        if (!verifying) {
            Banner(Risk.WARN, "Write these 24 words on paper, in order, and keep them in a safe place. Do not take photos and do not store them on any online device. Losing the words means losing the funds.")
            Box(Modifier.secret("24 recovery words (content hidden)")) { InfoCard {
                words.chunked(2).forEachIndexed { row, pair ->
                    Row {
                        pair.forEachIndexed { col, w ->
                            val n = row * 2 + col + 1
                            Text("%2d. %s".format(java.util.Locale.US, n, w), fontFamily = FontFamily.Monospace, modifier = Modifier.width(160.dp))
                        }
                    }
                }
            } }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { written = !written }) {
                Checkbox(checked = written, onCheckedChange = { written = it })
                Text("I have written them down")
            }
            Button(onClick = { verifying = true }, enabled = written, modifier = Modifier.fillMaxWidth()) { Text("Next: verify") }
        } else {
            Text("Enter the words at these positions to confirm that you wrote them down correctly.")
            checks.forEachIndexed { i, pos ->
                SecretBox("Word ${pos + 1}", answers.value[i], active = i == activeCheck, onClick = { activeCheck = i })
            }
            val ok = checks.withIndex().all { (i, pos) -> answers.value[i] == words[pos] }
            Button(onClick = { onNext(words) }, enabled = ok, modifier = Modifier.fillMaxWidth()) { Text("Correct, next") }
            OutlinedButton(onClick = { verifying = false }, modifier = Modifier.fillMaxWidth()) { Text("Show the recovery words again") }
        }
    }
}

@Composable
fun ConfigureScreen(
    words: List<String>,
    defaultName: String,
    onBack: () -> Unit,
    onSave: (passphrase: String, scheme: PathScheme, pinOnly: Boolean, name: String) -> Unit,
) {
    var pinOnly by remember { mutableStateOf(true) }
    var name by remember { mutableStateOf(defaultName) }
    var usePassphrase by remember { mutableStateOf(false) }
    var passphrase by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    // 0 = passphrase, 1 = confirmation, null = in-app keyboard hidden.
    var activePass by remember { mutableStateOf<Int?>(null) }
    var showPass by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    var scheme by remember { mutableStateOf(PathScheme.BIP44_CHANGE) }
    var preview by remember { mutableStateOf<String?>(null) }
    val effectivePass = if (usePassphrase) passphrase else ""

    LaunchedEffect(words, effectivePass, scheme) {
        preview = null
        delay(300)
        preview = withContext(Dispatchers.Default) {
            val seed = Bip39.toSeed(words, effectivePass)
            try { AccountDeriver.derive(seed, scheme, 1)[0].address } finally { seed.fill(0) }
        }
    }

    Page("Wallet settings", onBack, bottomBar = {
        val target = activePass
        if (usePassphrase && target != null) {
            fun edit(f: (String) -> String) { when (activePass) { 0 -> passphrase = f(passphrase); 1 -> confirm = f(confirm) } }
            // A new field starts with shift off and the letters page.
            key(target) { InAppKeyboard(letters = false, onChar = { c -> edit { it + c } }, onBackspace = { edit { it.dropLast(1) } },
                onSpace = { edit { "$it " } }, onDone = { activePass = if (activePass == 0) 1 else null }) }
        }
    }) {
        OutlinedTextField(name, { name = it.take(32) }, label = { Text("Wallet name") }, singleLine = true,
            modifier = Modifier.fillMaxWidth().onFocusChanged { if (it.isFocused) activePass = null })
        Label("Derivation path")
        PathScheme.entries.forEach { s ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { scheme = s }) {
                RadioButton(selected = scheme == s, onClick = { scheme = s })
                Column {
                    Text(s.label, fontFamily = FontFamily.Monospace)
                    Label(s.description)
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = usePassphrase, onCheckedChange = { usePassphrase = it; activePass = if (it) 0 else null; focus.clearFocus() })
            Text("  Use a BIP39 passphrase (the “25th word”)", modifier = Modifier.padding(start = 8.dp))
        }
        if (usePassphrase) {
            SecretBox("BIP39 passphrase", passphrase, active = activePass == 0, masked = !showPass, onClick = { focus.clearFocus(); activePass = 0 })
            SecretBox("Enter it again", confirm, active = activePass == 1, masked = !showPass, onClick = { focus.clearFocus(); activePass = 1 })
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { showPass = !showPass }) {
                Checkbox(checked = showPass, onCheckedChange = { showPass = it })
                Text("Show passphrase")
            }
            Label("The passphrase is entered with the in-app keyboard; the system keyboard is not involved. Letters, digits, spaces and all symbols on the keyboard are supported.")
            Banner(Risk.WARN, "The BIP39 passphrase is not part of the recovery words, and this device does not store it. Restoring needs both the words and exactly the same passphrase (case, spaces and symbols matter). A wrong passphrase gives no error, but a different, empty wallet. Back up the passphrase offline, and note the address of account 1 below to check a restore.")
            if (passphrase.length > MAX_PASSPHRASE || confirm.length > MAX_PASSPHRASE)
                Banner(Risk.DANGER, "The passphrase is longer than $MAX_PASSPHRASE characters and cannot be saved. It is never cut off; check your input.")
            else if (confirm.isNotEmpty() && confirm != passphrase) Banner(Risk.WARN, "The two entries differ")
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = pinOnly, onCheckedChange = { pinOnly = it })
            Column(Modifier.padding(start = 12.dp)) {
                Text("Sign only with the screen lock (PIN, pattern or password; no fingerprint)")
                Label("Under threat, a finger is much easier to force than a password. You can change this in the settings at any time.")
            }
        }
        InfoCard {
            Label("Address of account 1 (compare it with your existing wallet)")
            Mono(preview ?: "Calculating…", highlight = preview != null)
        }
        val valid = !usePassphrase || (passphrase.isNotEmpty() && passphrase == confirm && passphrase.length <= MAX_PASSPHRASE)
        Button(onClick = { onSave(effectivePass, scheme, pinOnly, name.trim().ifEmpty { defaultName }) }, enabled = valid && preview != null, modifier = Modifier.fillMaxWidth()) {
            Text("Encrypt and save")
        }
        Label("Saving needs authentication. The seed is encrypted with a key in the system keystore (StrongBox secure element if available, otherwise TEE); the wallet page then shows the actual level. Every signature needs its own authentication, on the spot or (transactions only) unlocked up to 3 minutes before.")
    }
}
