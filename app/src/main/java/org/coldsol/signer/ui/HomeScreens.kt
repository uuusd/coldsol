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

enum class Tab(val label: String) { WALLETS("Wallets"), SCAN("Scan"), SETTINGS("Settings") }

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
    Page("Wallets", bottomInset = false, actions = {
        IconButton(onClick = onAdd) { Icon(ColdIcons.Add, contentDescription = "Add wallet") }
    }) {
        if (damaged.isNotEmpty()) {
            Banner(Risk.DANGER, "The local record of ${damaged.size} wallet(s) is damaged or incomplete. Its addresses are no longer shown, so that nothing is received at a wrong address. No data was deleted. First import the wallet again with its recovery words and check the address of account 1, then remove the damaged record.")
            OutlinedButton(onClick = onDamaged, modifier = Modifier.fillMaxWidth()) { Text("Remove damaged records") }
        }
        wallets.forEach { w ->
            ListCard {
                ListRow(
                    title = w.name,
                    subtitle = "Solana · ${w.accounts.size} account(s) · ${w.fingerprint.toHex()}",
                    onClick = { onOpen(w) },
                ) { WalletAvatar(w.name, w.fingerprint) }
            }
        }
        OutlinedButton(onClick = onAdd, modifier = Modifier.fillMaxWidth()) {
            Icon(ColdIcons.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Text("Add wallet", modifier = Modifier.padding(start = 6.dp))
        }
        Label("The wallet for signing is chosen by the master fingerprint in the request; you do not need to switch first.")
    }
}

/** Pre-unlocked wallet shown on the scan tab: its name and the seconds left before it locks itself. */
class UnlockState(val walletName: String, val secondsLeft: Long)

@Composable
fun DamagedScreen(records: List<DamagedRecord>, onBack: () -> Unit, onRemove: (DamagedRecord) -> Unit) {
    Page("Damaged records", onBack) {
        Banner(Risk.DANGER, "Removing a record permanently erases its encrypted seed from this device; only the recovery words can restore it. First import the wallet again with its recovery words (and BIP39 passphrase, if any) and check the address of account 1.")
        records.forEach { r ->
            key(r.id) {
                var confirm by remember { mutableStateOf("") }
                InfoCard {
                    Text(r.name, fontWeight = FontWeight.SemiBold)
                    Label("Record ID ${r.id}")
                    Label("Type DELETE to confirm. If the seed can still be decrypted, you must authenticate.")
                    OutlinedTextField(confirm, { confirm = it }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedButton(onClick = { onRemove(r) }, enabled = isDeleteWord(confirm), modifier = Modifier.fillMaxWidth()) { Text("Remove this record") }
                }
            }
        }
    }
}

private fun isDeleteWord(s: String) = s.trim().let { it == "DELETE" }

@Composable
fun ScanTab(
    wallets: List<Wallet>,
    unlocked: UnlockState?,
    onUnlock: (Wallet) -> Unit,
    onLock: () -> Unit,
    onScanned: (UR) -> Unit,
    onError: (String) -> Unit,
) {
    Page("Scan a signing request", bottomInset = false) {
        PreUnlockCard(wallets, unlocked, onUnlock, onLock)
        Label("Scan the animated QR code shown by Solflare")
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
                    Text("Unlocked: ${unlocked.walletName}", color = Green, fontWeight = FontWeight.SemiBold)
                    Label("Locks in %d:%02d · locks right after one signature".format(unlocked.secondsLeft / 60, unlocked.secondsLeft % 60))
                }
                OutlinedButton(onClick = onLock) { Text("Lock") }
            }
            Label("Now create the transaction in Solflare. After scanning and reviewing it, sign without entering the password again.")
        } else {
            Text("Long password? Unlock before you create the transaction", fontWeight = FontWeight.SemiBold)
            Label("Enter the password here first, then create the transaction in Solflare. Within 3 minutes you can sign without entering it again. One signature, turning off the screen or leaving the app locks immediately.")
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                wallets.forEach { w ->
                    OutlinedButton(onClick = { onUnlock(w) }) { Text(if (wallets.size == 1) "Unlock in advance" else w.name) }
                }
            }
        }
    }
}

@Composable
fun SettingsTab(wallets: List<Wallet>, addressBookSize: Int, historySize: Int, onClearAddressBook: () -> Unit, onClearHistory: () -> Unit) {
    Page("Settings", bottomInset = false) {
        Label("Verified recipients (address book)")
        InfoCard {
            Text("$addressBookSize token account(s) linked to their wallet")
            Label("After a successful signature, token accounts whose owner the transaction proves (and those you checked by hand) are remembered, and later transfers to the same recipient show the wallet address directly. Every record is derived and checked again before use.")
        }
        OutlinedButton(onClick = onClearAddressBook, enabled = addressBookSize > 0, modifier = Modifier.fillMaxWidth()) { Text("Clear address book") }

        Label("Recipient history")
        InfoCard {
            Text("$historySize recipient wallet(s) remembered")
            Label("For every transfer you sign, the recipient wallet address and the number of signatures are remembered (only these; signed but never broadcast transfers count too). Later reviews show “never signed” or “signed N times”, and warn in red about an address with the same start and end but a different middle (address poisoning), which needs an explicit confirmation before signing.")
        }
        OutlinedButton(onClick = onClearHistory, enabled = historySize > 0, modifier = Modifier.fillMaxWidth()) { Text("Clear history") }

        Label("About")
        InfoCard {
            Text("ColdSol ${BuildConfig.VERSION_NAME}", fontWeight = FontWeight.SemiBold)
            Label("${wallets.size} wallet(s) · no network permission")
            ProtectionSummary(wallets)
            Label("Name, derivation path, unlock method and deletion of a wallet are behind the gear at the top right of its page.")
        }
    }
}

/** How the seeds on this device are really protected, as the Keystore reports it for each wallet. */
@Composable
private fun ProtectionSummary(wallets: List<Wallet>) {
    if (wallets.isEmpty()) return
    val levels = remember(wallets.map { it.id }) { wallets.map { it.seedStore.protection() } }
    val counts = levels.groupingBy { it }.eachCount()
    Label("Seed encryption: " + counts.entries.joinToString(", ") { (p, n) -> if (wallets.size == 1) p.label else "${p.label} ×$n" })
    if (levels.any { !it.hardware }) Text("The seed of at least one wallet has no confirmed hardware protection; see the wallet page.", color = DangerColor, fontSize = 13.sp, fontWeight = FontWeight.Bold)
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
        IconButton(onClick = onSettings) { Icon(ColdIcons.Settings, contentDescription = "Wallet settings") }
    }) {
        InfoCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                WalletAvatar(wallet.name, wallet.fingerprint, 56.dp)
                Column {
                    Text(wallet.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Label("Master fingerprint ${wallet.fingerprint.toHex()}")
                    Label("${wallet.scheme.label} · ${if (wallet.pinOnly) "Screen lock only" else "Biometrics or screen lock"}")
                    val protection = remember(wallet.id) { wallet.seedStore.protection() }
                    if (protection.hardware) Label(protection.label)
                    else Text(protection.label, color = DangerColor, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        var lost by remember(wallet) { mutableStateOf(false) }
        LaunchedEffect(wallet) { lost = withContext(Dispatchers.IO) { wallet.seedStore.isLost() } }
        if (lost) Banner(Risk.DANGER, "The system key of this wallet is no longer valid (the screen lock may have been removed) or its encrypted seed file is damaged. It can no longer sign. Import the recovery words again to repair this wallet automatically. Do not receive funds here before that.")
        Button(onClick = onConnect, modifier = Modifier.fillMaxWidth()) {
            Icon(ColdIcons.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
            Text("Sync to Solflare", modifier = Modifier.padding(start = 6.dp))
        }
        Label("Accounts")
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
            Label("Receive address")
            Mono(account.address)
            Label("Derivation path ${account.path}")
        }
        Label("This is a public receive address. Your online phone can scan it to check that Solflare shows the same address.")
    }
}

@Composable
fun ConnectScreen(wallet: Wallet, onBack: () -> Unit) {
    val ur = remember(wallet.id, wallet.scheme) {
        UR(KeystoneUr.TYPE_MULTI_ACCOUNTS, KeystoneUr.encodeMultiAccounts(wallet.fingerprint, wallet.accounts.map { it.path to it.publicKey }))
    }
    Page("Sync to Solflare", onBack) {
        Text("${wallet.name}: in Solflare on your online phone: Add wallet → Connect hardware wallet → Keystone, then scan the animated QR code below.")
        AnimatedUrQr(ur)
        Label("The QR code contains only public keys and derivation paths, nothing secret. Solflare shows every wallet as a separate Keystone.")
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
    Page("Wallet settings", onBack) {
        Label("Name")
        OutlinedTextField(name, { name = it.take(32) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedButton(onClick = { onRename(name.trim()) }, enabled = name.isNotBlank() && name.trim() != wallet.name, modifier = Modifier.fillMaxWidth()) {
            Text("Save name")
        }

        Label("Derivation path (after a change, connect again in Solflare)")
        PathScheme.entries.forEach { s ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { selected = s }) {
                RadioButton(selected = selected == s, onClick = { selected = s })
                Column {
                    Text(s.label, fontFamily = FontFamily.Monospace)
                    Label(s.description)
                }
            }
        }
        Button(onClick = { onChangeScheme(selected) }, enabled = selected != wallet.scheme, modifier = Modifier.fillMaxWidth()) { Text("Use the new path") }

        Label("Authentication for signing")
        InfoCard {
            Text(if (wallet.pinOnly) "Now: screen lock only (PIN, pattern or password)" else "Now: biometrics or screen lock")
            Label("Changing this creates a new key in the system keystore (StrongBox secure element if available, otherwise TEE) and encrypts the seed again. You need to authenticate twice.")
        }
        OutlinedButton(onClick = { onChangeAuth(!wallet.pinOnly) }, modifier = Modifier.fillMaxWidth()) {
            Text(if (wallet.pinOnly) "Allow biometrics" else "Use screen lock only")
        }

        Label("Delete wallet")
        Banner(Risk.DANGER, "Deleting erases the encrypted seed of this wallet from this device; only your backup can restore it. Other wallets are not affected.")
        BackupReminder(wallet)
        Label("Type DELETE and authenticate to confirm. A wallet with an invalid key or a damaged seed file cannot be authenticated and is deleted right away.")
        OutlinedTextField(confirmText, { confirmText = it }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedButton(onClick = onDelete, enabled = isDeleteWord(confirmText), modifier = Modifier.fillMaxWidth()) {
            Text("Delete this wallet")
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
        Text("Check your backup before deleting", fontWeight = FontWeight.SemiBold)
        Label("· Recovery words: all words, in the right order.")
        Label("· BIP39 passphrase (the “25th word”): if one was set, restoring needs exactly the same passphrase (case, spaces and symbols matter). A wrong or missing passphrase gives no error, but a different, empty wallet.")
        Label("· Derivation path: ${wallet.scheme.label}. Choose the same path when restoring.")
        Label("· After restoring, compare:")
        if (wallet.accounts.isNotEmpty()) Mono("Master fingerprint ${wallet.fingerprint.toHex()}\nAccount 1 ${wallet.accounts[0].address}")
        else Mono("Master fingerprint ${wallet.fingerprint.toHex()}")
        Label("Only if they match is it the same wallet.")
    }
}
