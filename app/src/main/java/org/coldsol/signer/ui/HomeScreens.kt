package org.coldsol.signer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.coldsol.signer.BuildConfig
import org.coldsol.signer.vault.Account
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.sparrowwallet.hummingbird.UR
import org.coldsol.signer.crypto.toHex
import org.coldsol.signer.solana.Risk
import org.coldsol.signer.ur.KeystoneUr
import org.coldsol.signer.vault.PathScheme
import org.coldsol.signer.vault.DamagedRecord
import org.coldsol.signer.vault.Wallet

enum class Tab(val label: String) { WALLETS("钱包"), SCAN("扫描"), SETTINGS("设置") }

/** Bottom navigation, as in AirGap Vault: wallets, scan, settings. */
@Composable
fun TabBar(selected: Tab, onSelect: (Tab) -> Unit) {
    NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceVariant) {
        Tab.entries.forEach { t ->
            val icon = when (t) { Tab.WALLETS -> ColdIcons.Wallet; Tab.SCAN -> ColdIcons.Scan; Tab.SETTINGS -> ColdIcons.Settings }
            NavigationBarItem(
                selected = t == selected,
                onClick = { onSelect(t) },
                icon = { Icon(icon, contentDescription = null) },
                label = { Text(t.label) },
            )
        }
    }
}

@Composable
fun WalletsTab(wallets: List<Wallet>, damaged: List<DamagedRecord>, onOpen: (Wallet) -> Unit, onAdd: () -> Unit, onDamaged: () -> Unit) {
    Page("钱包", bottomInset = false, actions = {
        IconButton(onClick = onAdd) { Icon(ColdIcons.Add, contentDescription = "添加钱包") }
    }) {
        if (damaged.isNotEmpty()) {
            Banner(Risk.DANGER, "有 ${damaged.size} 个钱包的本机记录损坏或不完整，已停止显示它的地址，以免收款到错误地址。数据没有删除。请先用助记词重新导入，核对账户 1 的地址，再移除损坏的记录。")
            OutlinedButton(onClick = onDamaged, modifier = Modifier.fillMaxWidth()) { Text("移除损坏的记录") }
        }
        wallets.forEach { w ->
            ListCard {
                ListRow(
                    title = w.name,
                    subtitle = "Solana · ${w.accounts.size} 个账户 · ${w.fingerprint.toHex()}",
                    onClick = { onOpen(w) },
                ) { WalletAvatar(w.name, w.fingerprint) }
            }
        }
        OutlinedButton(onClick = onAdd, modifier = Modifier.fillMaxWidth()) {
            Icon(ColdIcons.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Text("添加钱包", modifier = Modifier.padding(start = 6.dp))
        }
        Label("签名时按请求中的主指纹自动选择对应的钱包，不需要先切换。")
    }
}

/** Pre-unlocked wallet shown on the scan tab: its name and the seconds left before it locks itself. */
class UnlockState(val walletName: String, val secondsLeft: Long)

@Composable
fun DamagedScreen(records: List<DamagedRecord>, onBack: () -> Unit, onRemove: (DamagedRecord) -> Unit) {
    Page("损坏的记录", onBack) {
        Banner(Risk.DANGER, "移除后，本机上这条记录的加密种子会被永久清除，只能用助记词恢复。请先用助记词（和 BIP39 密码，如果有）重新导入这个钱包，并核对账户 1 的地址。")
        records.forEach { r ->
            key(r.id) {
                var confirm by remember { mutableStateOf("") }
                InfoCard {
                    Text(r.name, fontWeight = FontWeight.SemiBold)
                    Label("记录编号 ${r.id}")
                    Label("输入 DELETE（或“删除”）以确认。种子还能解密时，需要验证身份。")
                    OutlinedTextField(confirm, { confirm = it }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedButton(onClick = { onRemove(r) }, enabled = isDeleteWord(confirm), modifier = Modifier.fillMaxWidth()) { Text("移除这条记录") }
                }
            }
        }
    }
}

private fun isDeleteWord(s: String) = s.trim().let { it == "DELETE" || it == "删除" }

@Composable
fun ScanTab(
    wallets: List<Wallet>,
    unlocked: UnlockState?,
    onUnlock: (Wallet) -> Unit,
    onLock: () -> Unit,
    onScanned: (UR) -> Unit,
    onError: (String) -> Unit,
) {
    Page("扫描签名请求", bottomInset = false) {
        PreUnlockCard(wallets, unlocked, onUnlock, onLock)
        Label("扫描 Solflare 显示的动态二维码")
        UrScanner(onResult = onScanned, onError = onError)
    }
}

/**
 * Solflare's transaction expires about 60–90 s after it is built. Typing a long password after reviewing eats
 * most of that, so the password can be entered first, before starting the transfer in Solflare.
 */
@Composable
private fun PreUnlockCard(wallets: List<Wallet>, unlocked: UnlockState?, onUnlock: (Wallet) -> Unit, onLock: () -> Unit) {
    InfoCard {
        if (unlocked != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("已解锁：${unlocked.walletName}", color = Green, fontWeight = FontWeight.SemiBold)
                    Label("%d:%02d 后自动锁定 · 签一笔后立即锁定".format(unlocked.secondsLeft / 60, unlocked.secondsLeft % 60))
                }
                OutlinedButton(onClick = onLock) { Text("锁定") }
            }
            Label("现在去 Solflare 发起交易，扫码审阅后直接点签名，不用再输入密码。")
        } else {
            Text("密码较长？先解锁再发起交易", fontWeight = FontWeight.SemiBold)
            Label("先在这里输入密码，再去 Solflare 发起交易。3 分钟内签名不用再输入密码；签一笔、熄屏或离开本 App 都会立即锁定。")
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                wallets.forEach { w ->
                    OutlinedButton(onClick = { onUnlock(w) }) { Text(if (wallets.size == 1) "预先解锁" else w.name) }
                }
            }
        }
    }
}

@Composable
fun SettingsTab(wallets: List<Wallet>, addressBookSize: Int, historySize: Int, onClearAddressBook: () -> Unit, onClearHistory: () -> Unit) {
    Page("设置", bottomInset = false) {
        Label("已验证的收款人（地址簿）")
        InfoCard {
            Text("已记住 $addressBookSize 个代币账户与钱包的对应关系")
            Label("签名成功后，交易中能证明归属的代币账户（以及你手动核对过的）会被记住，以后转给同一收款人时直接显示钱包地址。每条记录使用前都会重新推导校验。")
        }
        OutlinedButton(onClick = onClearAddressBook, enabled = addressBookSize > 0, modifier = Modifier.fillMaxWidth()) { Text("清空地址簿") }

        Label("收款地址记录")
        InfoCard {
            Text("已记住 $historySize 个收款钱包")
            Label("每签一笔转账，就记住收款钱包地址和签名次数（只有地址和次数；签了但没广播的也算）。之后审阅时会显示“从未签过”或“签过 N 笔”，并对首尾相同但中间不同的地址（地址投毒）发出红色警告，必须勾选确认才能签名。")
        }
        OutlinedButton(onClick = onClearHistory, enabled = historySize > 0, modifier = Modifier.fillMaxWidth()) { Text("清空记录") }

        Label("关于")
        InfoCard {
            Text("ColdSol ${BuildConfig.VERSION_NAME}", fontWeight = FontWeight.SemiBold)
            Label("${wallets.size} 个钱包 · 无网络权限")
            ProtectionSummary(wallets)
            Label("钱包的名称、派生路径、解锁方式和删除，在钱包页右上角的齿轮里。")
        }
    }
}

/** How the seeds on this device are really protected, as the Keystore reports it for each wallet. */
@Composable
private fun ProtectionSummary(wallets: List<Wallet>) {
    if (wallets.isEmpty()) return
    val levels = remember(wallets.map { it.id }) { wallets.map { it.seedStore.protection() } }
    val counts = levels.groupingBy { it }.eachCount()
    Label("种子加密：" + counts.entries.joinToString("，") { (p, n) -> if (wallets.size == 1) p.label else "${p.label} ×$n" })
    if (levels.any { !it.hardware }) Text("有钱包的种子没有确认的硬件保护，详见钱包页。", color = DangerColor, fontSize = 13.sp, fontWeight = FontWeight.Bold)
}

@Composable
fun WalletScreen(
    wallet: Wallet,
    onBack: () -> Unit,
    onConnect: () -> Unit,
    onAccount: (Account) -> Unit,
    onSettings: () -> Unit,
) {
    Page(wallet.name, onBack, actions = {
        IconButton(onClick = onSettings) { Icon(ColdIcons.Settings, contentDescription = "钱包设置") }
    }) {
        InfoCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                WalletAvatar(wallet.name, wallet.fingerprint, 56.dp)
                Column {
                    Text(wallet.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Label("主指纹 ${wallet.fingerprint.toHex()}")
                    Label("${wallet.scheme.label} · ${if (wallet.pinOnly) "仅锁屏密码" else "指纹等生物识别，或锁屏密码"}")
                    val protection = remember(wallet.id) { wallet.seedStore.protection() }
                    if (protection.hardware) Label(protection.label)
                    else Text(protection.label, color = DangerColor, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        var lost by remember(wallet) { mutableStateOf(false) }
        LaunchedEffect(wallet) { lost = withContext(Dispatchers.IO) { wallet.seedStore.isLost() } }
        if (lost) Banner(Risk.DANGER, "这个钱包的系统密钥已失效（可能取消过锁屏），或加密的种子文件已损坏，不能再签名。请用助记词重新导入，会自动修复这个钱包。修复前不要再往这里收款。")
        Button(onClick = onConnect, modifier = Modifier.fillMaxWidth()) {
            Icon(ColdIcons.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
            Text("同步到 Solflare", modifier = Modifier.padding(start = 6.dp))
        }
        Label("账户")
        ListCard {
            wallet.accounts.forEachIndexed { i, a ->
                if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.background)
                ListRow(title = a.label, subtitle = shortAddress(a.address), monoSubtitle = true, onClick = { onAccount(a) }) { SolBadge() }
            }
        }
    }
}

@Composable
private fun SolBadge() {
    Box(Modifier.size(36.dp).clip(CircleShape).background(Purple.copy(alpha = 0.2f)), contentAlignment = Alignment.Center) {
        Text("SOL", color = Purple, fontWeight = FontWeight.Bold, fontSize = 11.sp)
    }
}

/** One account's receive address, as a QR the online phone can scan and compare against Solflare. */
@Composable
fun AccountScreen(wallet: Wallet, account: Account, onBack: () -> Unit) {
    Page("${wallet.name} · ${account.label}", onBack) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) { StaticQr(account.address) }
        InfoCard {
            Label("收款地址")
            Mono(account.address)
            Label("派生路径 ${account.path}")
        }
        Label("这是公开的收款地址，可以给联网手机扫码，核对 Solflare 中显示的地址是否一致。")
    }
}

@Composable
fun ConnectScreen(wallet: Wallet, onBack: () -> Unit) {
    val ur = remember(wallet.id, wallet.scheme) {
        UR(KeystoneUr.TYPE_MULTI_ACCOUNTS, KeystoneUr.encodeMultiAccounts(wallet.fingerprint, wallet.accounts.map { it.path to it.publicKey }))
    }
    Page("同步到 Solflare", onBack) {
        Text("${wallet.name}：在联网手机的 Solflare 中：添加钱包 → 连接硬件钱包 → 选择 Keystone，然后扫描下面的动态二维码。")
        AnimatedUrQr(ur)
        Label("二维码只包含公钥和派生路径，不包含任何私密信息。每个钱包在 Solflare 里会显示为一台独立的 Keystone。")
    }
}

@Composable
fun WalletSettingsScreen(
    wallet: Wallet,
    onBack: () -> Unit,
    onRename: (String) -> Unit,
    onChangeScheme: (PathScheme) -> Unit,
    onChangeAuth: (pinOnly: Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    var name by remember { mutableStateOf(wallet.name) }
    var selected by remember { mutableStateOf(wallet.scheme) }
    var confirmText by remember { mutableStateOf("") }
    Page("钱包设置", onBack) {
        Label("名称")
        OutlinedTextField(name, { name = it.take(32) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedButton(onClick = { onRename(name.trim()) }, enabled = name.isNotBlank() && name.trim() != wallet.name, modifier = Modifier.fillMaxWidth()) {
            Text("保存名称")
        }

        Label("派生路径（更改后需要在 Solflare 中重新连接）")
        PathScheme.entries.forEach { s ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { selected = s }) {
                RadioButton(selected = selected == s, onClick = { selected = s })
                Column {
                    Text(s.label, fontFamily = FontFamily.Monospace)
                    Label(s.description)
                }
            }
        }
        Button(onClick = { onChangeScheme(selected) }, enabled = selected != wallet.scheme, modifier = Modifier.fillMaxWidth()) { Text("应用新路径") }

        Label("签名时的身份验证")
        InfoCard {
            Text(if (wallet.pinOnly) "当前：仅锁屏密码（PIN、图案或密码）" else "当前：指纹等生物识别，或锁屏密码")
            Label("切换时会在系统密钥库中生成新密钥（优先 StrongBox 安全芯片，其次 TEE）重新加密种子，需要先后验证两次。")
        }
        OutlinedButton(onClick = { onChangeAuth(!wallet.pinOnly) }, modifier = Modifier.fillMaxWidth()) {
            Text(if (wallet.pinOnly) "改为允许生物识别" else "改为仅锁屏密码")
        }

        Label("删除钱包")
        Banner(Risk.DANGER, "删除后本机上这个钱包的加密种子会被清除，只能用备份恢复。其他钱包不受影响。")
        BackupReminder(wallet)
        Label("输入 DELETE（或“删除”）并验证身份以确认。密钥已失效或种子文件已损坏的钱包无法验证身份，输入后直接删除。")
        OutlinedTextField(confirmText, { confirmText = it }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedButton(onClick = onDelete, enabled = isDeleteWord(confirmText), modifier = Modifier.fillMaxWidth()) {
            Text("删除这个钱包")
        }
    }
}

/**
 * What a restore needs. The app never stores the BIP39 passphrase or whether one was used, so it says what to check
 * instead: a different (or forgotten) passphrase, or another path scheme, silently gives other, empty addresses.
 */
@Composable
private fun BackupReminder(wallet: Wallet) {
    InfoCard {
        Text("删除前确认你的备份", fontWeight = FontWeight.SemiBold)
        Label("· 助记词：全部单词，顺序正确。")
        Label("· BIP39 密码（第 25 个词）：如果创建时设置过，恢复时必须输入完全相同的密码（区分大小写、空格和符号）。密码不对或漏填不会报错，而是得到另一个空钱包。")
        Label("· 派生路径：${wallet.scheme.label}。恢复时选择同一种路径。")
        Label("· 恢复后请核对：")
        if (wallet.accounts.isNotEmpty()) Mono("主指纹 ${wallet.fingerprint.toHex()}\n账户 1 ${wallet.accounts[0].address}")
        else Mono("主指纹 ${wallet.fingerprint.toHex()}")
        Label("一致才说明恢复的是同一个钱包。")
    }
}
