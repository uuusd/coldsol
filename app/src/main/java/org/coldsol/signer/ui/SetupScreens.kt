package org.coldsol.signer.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.material3.TextButton
import androidx.compose.foundation.text.KeyboardOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.coldsol.signer.crypto.Bip39
import org.coldsol.signer.solana.Risk
import org.coldsol.signer.vault.AccountDeriver
import org.coldsol.signer.vault.PathScheme
import java.security.SecureRandom

/** Keyboard settings that keep the IME from learning or suggesting secret words. */
private val SecretKeyboard = KeyboardOptions(
    capitalization = KeyboardCapitalization.None,
    autoCorrectEnabled = false,
    keyboardType = KeyboardType.Password,
)

@Composable
fun WelcomeScreen(onImport: () -> Unit, onGenerate: () -> Unit, onBack: (() -> Unit)? = null) {
    Page(if (onBack == null) "ColdSol 离线签名" else "添加钱包", onBack) {
        Text("这是一个永不联网的 Solana 冷钱包签名器。它没有网络权限，私钥只保存在本机，并由安全芯片加密。")
        Text("联网手机上的 Solflare 会把它识别为一台 Keystone 硬件钱包：通过二维码配对、发起交易，本机审阅后签名。")
        Button(onClick = onImport, modifier = Modifier.fillMaxWidth()) { Text("导入已有助记词") }
        OutlinedButton(onClick = onGenerate, modifier = Modifier.fillMaxWidth()) { Text("生成新助记词（24 个单词）") }
    }
}

@Composable
fun ImportScreen(bip39: Bip39, onBack: () -> Unit, onNext: (List<String>) -> Unit) {
    // Typed on the in-app keyboard only (see SecureInput.kt): the system input method never sees the words.
    var text by remember { mutableStateOf("") }
    val words = Bip39.normalize(text)
    val lastPartial = if (text.endsWith(" ")) "" else words.lastOrNull().orEmpty()
    // Don't complain about the word that is still being typed.
    val lastDone = lastPartial.isEmpty() || bip39.isWord(lastPartial)
    val error = if (words.size in Bip39.VALID_LENGTHS && lastDone) bip39.validate(words) else null
    val sugg = bip39.suggestions(lastPartial).filter { it != lastPartial }
    Page("导入助记词", onBack, bottomBar = {
        if (sugg.isNotEmpty()) Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            sugg.forEach { w -> OutlinedButton(onClick = { text = text.dropLast(lastPartial.length) + w + " " }) { Text(w) } }
        }
        InAppKeyboard(
            letters = true,
            onChar = { c -> if (text.length < 24 * 9) text += c },
            onBackspace = { text = text.dropLast(1) },
            onSpace = { if (text.isNotEmpty() && !text.endsWith(" ")) text += " " },
        )
    }) {
        Text("按顺序输入 12 或 24 个英文单词，用空格分隔。")
        SecretBox("助记词", text, active = true, onClick = {}, minLines = 4)
        val unknown = words.dropLast(if (lastPartial.isEmpty()) 0 else 1).filterNot { bip39.isWord(it) }
        Label("已输入 ${words.size} 个单词 · 使用下方的应用内键盘输入，不经过系统输入法")
        if (unknown.isNotEmpty()) Banner(Risk.WARN, "不在词表中: ${unknown.joinToString(" ")}")
        if (error != null) Banner(Risk.DANGER, error)
        Button(
            onClick = { onNext(words); text = "" },
            enabled = words.size in Bip39.VALID_LENGTHS && lastDone && error == null,
            modifier = Modifier.fillMaxWidth(),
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
            if (checkSugg.isNotEmpty()) Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                checkSugg.forEach { w -> OutlinedButton(onClick = { edit { w }; if (activeCheck < 2) activeCheck++ }) { Text(w) } }
            }
            InAppKeyboard(letters = true, onChar = { c -> edit { it + c } }, onBackspace = { edit { it.dropLast(1) } }, onSpace = null)
        }
    }) {
        if (!verifying) {
            Banner(Risk.WARN, "用纸笔按顺序抄写这 24 个单词，放在安全的地方。不要拍照、不要存到任何联网设备。丢失助记词等于丢失资产。")
            InfoCard {
                words.chunked(2).forEachIndexed { row, pair ->
                    Row {
                        pair.forEachIndexed { col, w ->
                            val n = row * 2 + col + 1
                            Text("%2d. %s".format(n, w), fontFamily = FontFamily.Monospace, modifier = Modifier.width(160.dp))
                        }
                    }
                }
            }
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
    // Escape hatch for a passphrase with characters the in-app keyboard lacks (e.g. Chinese): the system IME then sees it.
    var systemIme by remember { mutableStateOf(false) }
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
        if (usePassphrase && !systemIme && target != null) {
            fun edit(f: (String) -> String) { if (target == 0) passphrase = f(passphrase) else confirm = f(confirm) }
            InAppKeyboard(letters = false, onChar = { c -> edit { it + c } }, onBackspace = { edit { it.dropLast(1) } },
                onSpace = { edit { "$it " } }, onDone = { activePass = if (target == 0) 1 else null })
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
            if (!systemIme) {
                SecretBox("BIP39 密码", passphrase, active = activePass == 0, masked = !showPass, onClick = { focus.clearFocus(); activePass = 0 })
                SecretBox("再次输入", confirm, active = activePass == 1, masked = !showPass, onClick = { focus.clearFocus(); activePass = 1 })
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { showPass = !showPass }) {
                    Checkbox(checked = showPass, onCheckedChange = { showPass = it })
                    Text("显示密码")
                }
                Label("密码用应用内键盘输入，不经过系统输入法。")
                TextButton(onClick = { systemIme = true; activePass = null }) { Text("密码含中文等键盘上没有的字符？改用系统输入法", fontSize = 13.sp) }
            } else {
                Banner(Risk.WARN, "正在使用系统输入法：输入法应用能看到你输入的密码。只在本机没有安装第三方输入法时使用。")
                OutlinedTextField(passphrase, { passphrase = it }, label = { Text("BIP39 密码") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = SecretKeyboard, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(confirm, { confirm = it }, label = { Text("再次输入") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = SecretKeyboard, modifier = Modifier.fillMaxWidth())
                TextButton(onClick = { systemIme = false }) { Text("改回应用内键盘", fontSize = 13.sp) }
            }
            if (passphrase.length > MAX_PASSPHRASE || confirm.length > MAX_PASSPHRASE)
                Banner(Risk.DANGER, "密码超过 $MAX_PASSPHRASE 个字符，无法保存。不会截断，请检查输入。")
            else if (confirm.isNotEmpty() && confirm != passphrase) Banner(Risk.WARN, "两次输入不一致")
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = pinOnly, onCheckedChange = { pinOnly = it })
            Column(Modifier.padding(start = 12.dp)) {
                Text("签名只接受锁屏 PIN（不用指纹）")
                Label("被胁迫时，按手指远比说出 PIN 容易。可以随时在设置里更改。")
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
        Label("保存时需要验证身份。种子由安全芯片中的密钥加密，之后每次签名都需要再次验证。")
    }
}
