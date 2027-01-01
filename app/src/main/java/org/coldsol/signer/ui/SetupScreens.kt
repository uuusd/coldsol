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
    Page(if (onBack == null) "ColdSol 离线签名" else "添加钱包", onBack) {
        Text("这是一个永不联网的 Solana 冷钱包签名器。它没有网络权限，私钥只保存在本机，由系统密钥库中的密钥加密（优先使用 StrongBox 安全芯片，其次 TEE；实际等级在钱包页显示）。")
        Text("联网手机上的 Solflare 会把它识别为一台 Keystone 硬件钱包：通过二维码配对、发起交易，本机审阅后签名。")
        Button(onClick = onImport, modifier = Modifier.fillMaxWidth()) { Text("导入已有助记词") }
        OutlinedButton(onClick = onGenerate, modifier = Modifier.fillMaxWidth()) { Text("生成新助记词（24 个单词）") }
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
    Page("导入助记词", onBack, bottomBar = {
        SuggestionRow(bip39.suggestions(entry.current).filter { it != entry.current }) { entry = entry.choose(it) }
        // Space turns a prefix that only one word starts with into that word; a letter no word continues with is greyed.
        InAppKeyboard(
            letters = true,
            onChar = { entry = entry.type(it) },
            onBackspace = { entry = entry.backspace(it) },
            onSpace = { entry = entry.space() },
            enabled = { entry.accepts(it) },
            spaceEnabled = { bip39.completion(entry.current) != null },
            spaceLabel = if (completion != null && completion != entry.current) "空格 补全" else "空格",
        )
    }) {
        Text("按顺序输入 12 或 24 个英文单词，用空格分隔。每个单词输入前 4 个字母后按空格即可补全。")
        Label("如果原钱包设置过 BIP39 密码（第 25 个词），下一步要输入完全相同的密码，否则会得到另一个钱包。")
        WordGrid("助记词（点某个词可以修改）", entry) { entry = entry.select(it) }
        Label("已输入 ${words.size} 个单词 · 使用下方的应用内键盘输入，不经过系统输入法")
        if (entry.broken.isNotEmpty()) Banner(Risk.WARN, "第 ${entry.broken.joinToString("、") { "${it + 1}" }} 个词没有输完，点一下可以修改")
        if (error != null) Box(Modifier.secret("助记词无效")) { Banner(Risk.DANGER, error) }
        val nextInView = remember { BringIntoViewRequester() }
        LaunchedEffect(ready) { if (ready) nextInView.bringIntoView() }
        Button(
            onClick = { onNext(words); entry = WordEntry(bip39) },
            enabled = ready,
            modifier = Modifier.fillMaxWidth().bringIntoViewRequester(nextInView),
        ) { Text("下一步") }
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

    Page(if (verifying) "确认备份" else "抄写助记词", onBack, bottomBar = {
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
                spaceLabel = if (completion != null && completion != typed()) "空格 补全" else "空格",
            )
        }
    }) {
        if (!verifying) {
            Banner(Risk.WARN, "用纸笔按顺序抄写这 24 个单词，放在安全的地方。不要拍照、不要存到任何联网设备。丢失助记词等于丢失资产。")
            Box(Modifier.secret("24 个助记词（内容已隐藏）")) { InfoCard {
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
                Text("我已经抄写好了")
            }
            Button(onClick = { verifying = true }, enabled = written, modifier = Modifier.fillMaxWidth()) { Text("下一步：验证") }
        } else {
            Text("请输入以下位置的单词，确认你的抄写正确。")
            checks.forEachIndexed { i, pos ->
                SecretBox("第 ${pos + 1} 个单词", answers.value[i], active = i == activeCheck, onClick = { activeCheck = i })
            }
            val ok = checks.withIndex().all { (i, pos) -> answers.value[i] == words[pos] }
            Button(onClick = { onNext(words) }, enabled = ok, modifier = Modifier.fillMaxWidth()) { Text("验证通过，下一步") }
            OutlinedButton(onClick = { verifying = false }, modifier = Modifier.fillMaxWidth()) { Text("再看一次助记词") }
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

    Page("钱包设置", onBack, bottomBar = {
        val target = activePass
        if (usePassphrase && target != null) {
            fun edit(f: (String) -> String) { when (activePass) { 0 -> passphrase = f(passphrase); 1 -> confirm = f(confirm) } }
            // A new field starts with shift off and the letters page.
            key(target) { InAppKeyboard(letters = false, onChar = { c -> edit { it + c } }, onBackspace = { edit { it.dropLast(1) } },
                onSpace = { edit { "$it " } }, onDone = { activePass = if (activePass == 0) 1 else null }) }
        }
    }) {
        OutlinedTextField(name, { name = it.take(32) }, label = { Text("钱包名称") }, singleLine = true,
            modifier = Modifier.fillMaxWidth().onFocusChanged { if (it.isFocused) activePass = null })
        Label("派生路径")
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
            Text("  使用 BIP39 密码（第 25 个词）", modifier = Modifier.padding(start = 8.dp))
        }
        if (usePassphrase) {
            SecretBox("BIP39 密码", passphrase, active = activePass == 0, masked = !showPass, onClick = { focus.clearFocus(); activePass = 0 })
            SecretBox("再次输入", confirm, active = activePass == 1, masked = !showPass, onClick = { focus.clearFocus(); activePass = 1 })
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { showPass = !showPass }) {
                Checkbox(checked = showPass, onCheckedChange = { showPass = it })
                Text("显示密码")
            }
            Label("密码用应用内键盘输入，不经过系统输入法。支持英文字母、数字、空格和键盘上的全部英文符号。")
            Banner(Risk.WARN, "BIP39 密码不在助记词里，本机也不保存它。恢复时必须同时有助记词和完全相同的密码（区分大小写、空格和符号）；密码不对不会报错，而是得到另一个空钱包。请把密码离线备份，并记下下面的账户 1 地址，恢复后用来核对。")
            if (passphrase.length > MAX_PASSPHRASE || confirm.length > MAX_PASSPHRASE)
                Banner(Risk.DANGER, "密码超过 $MAX_PASSPHRASE 个字符，无法保存。不会截断，请检查输入。")
            else if (confirm.isNotEmpty() && confirm != passphrase) Banner(Risk.WARN, "两次输入不一致")
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = pinOnly, onCheckedChange = { pinOnly = it })
            Column(Modifier.padding(start = 12.dp)) {
                Text("签名只接受锁屏密码（PIN、图案或密码，不用指纹）")
                Label("被胁迫时，按手指远比说出密码容易。可以随时在设置里更改。")
            }
        }
        InfoCard {
            Label("账户 1 地址（请与原钱包中的地址核对）")
            Mono(preview ?: "计算中…", highlight = preview != null)
        }
        val valid = !usePassphrase || (passphrase.isNotEmpty() && passphrase == confirm && passphrase.length <= MAX_PASSPHRASE)
        Button(onClick = { onSave(effectivePass, scheme, pinOnly, name.trim().ifEmpty { defaultName }) }, enabled = valid && preview != null, modifier = Modifier.fillMaxWidth()) {
            Text("加密保存")
        }
        Label("保存时需要验证身份。种子由系统密钥库中的密钥加密（优先 StrongBox 安全芯片，其次 TEE），保存后钱包页显示实际等级；之后每次签名都需要再次验证。")
    }
}
