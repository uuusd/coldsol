package org.coldsol.signer.ui

import android.app.KeyguardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.fragment.app.FragmentActivity
import com.sparrowwallet.hummingbird.UR
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import org.coldsol.signer.BuildConfig
import org.coldsol.signer.crypto.Bip39
import org.coldsol.signer.crypto.toHex
import org.coldsol.signer.ur.KeystoneUr
import org.coldsol.signer.ur.UrSession
import org.coldsol.signer.vault.AddressBook
import org.coldsol.signer.vault.RecipientHistory
import org.coldsol.signer.vault.RejectedException
import org.coldsol.signer.vault.Review
import org.coldsol.signer.vault.SeedStore
import org.coldsol.signer.vault.SignLogic
import org.coldsol.signer.vault.UnlockSession
import org.coldsol.signer.vault.Wallet
import org.coldsol.signer.vault.WalletStore

private const val NOT_CLEARED = "The history was not cleared: the data could not be written to storage"

private sealed class Screen {
    data object Welcome : Screen()
    data object AddWallet : Screen()
    data object Import : Screen()
    data object Generate : Screen()
    class Configure(val words: List<String>) : Screen()
    data class Tabs(val tab: Tab) : Screen()
    class Wallet(val id: String) : Screen()
    class AccountDetail(val id: String, val index: Int) : Screen()
    class Connect(val id: String) : Screen()
    class WalletSettings(val id: String) : Screen()
    class ReviewRequest(val walletId: String, val request: KeystoneUr.SignRequest, val review: Review) : Screen()
    class Signed(val ur: UR) : Screen()
    data object Damaged : Screen()
}

/**
 * One operation (create, re-key, delete, sign, ...) at a time in the whole process, prompts included: a second activity
 * instance must not prepare or remove keys of a wallet while the first one is waiting for the user's PIN.
 */
private val operation = AtomicBoolean(false)

/**
 * Where a pre-unlocked seed may stay: the scan tab, and the review of a request for that same wallet. Anywhere else
 * (another tab, a rejected request, another wallet's request, settings) it is wiped at once.
 */
private fun Screen.keepsUnlocked(walletId: String) =
    this == Screen.Tabs(Tab.SCAN) || (this is Screen.ReviewRequest && this.walletId == walletId && review is Review.Transaction)

class MainActivity : FragmentActivity() {
    // Debug-only injected QR parts; a state so a new injection reaches the running UI without rebuilding it.
    private var injected by mutableStateOf<List<String>?>(null)

    /** Another app's window covered the screen during the current gesture: the rest of it is dropped. */
    private var obscuredGesture = false

    /**
     * filterTouchesWhenObscured only drops touches that pass through another window. An overlay that covers just part
     * of the screen (FLAG_WINDOW_IS_PARTIALLY_OBSCURED) can still hide what is being confirmed, so a gesture flagged
     * either way is dropped (ACTION_CANCEL to the views if it was already under way) and the user is told why.
     * Android computes these flags when a gesture starts; an overlay that appears in the middle of one is not
     * flagged, which is why overlays are also hidden outright on Android 12+ (setHideOverlayWindows in onCreate).
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) obscuredGesture = false
        val flagged = ev.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0
        if (flagged && !obscuredGesture) {
            obscuredGesture = true
            if (ev.actionMasked != MotionEvent.ACTION_DOWN) {
                val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                super.dispatchTouchEvent(cancel)
                cancel.recycle()
            }
            Toast.makeText(this, "Another app's window is covering the screen, so this tap was ignored. Close the floating window and try again.", Toast.LENGTH_LONG).show()
        }
        if (obscuredGesture) return true
        return super.dispatchTouchEvent(ev)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // No screenshots, no screen recording, no thumbnail in the recents list.
        // Debug builds skip this so emulator tests can capture the screen.
        if (!BuildConfig.DEBUG) window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        // Other apps cannot draw over the review screen to trick a tap on "sign" (tapjacking).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) window.setHideOverlayWindows(true)
        // Android 11 has no setHideOverlayWindows: drop any touch that arrives while another window covers ours.
        window.decorView.filterTouchesWhenObscured = true
        // Android 14+: only services declared as accessibility tools may read this window. The recovery words are
        // hidden from every service on every version (see Modifier.secret).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            window.decorView.setAccessibilityDataSensitive(android.view.View.ACCESSIBILITY_DATA_SENSITIVE_YES)
        injected = debugInjectedParts(intent)
        val store = WalletStore.get(this)
        val addressBook = AddressBook(applicationContext)
        val history = RecipientHistory(applicationContext)
        val bip39 = Bip39(assets.open("bip39_english.txt").bufferedReader().readLines().map { it.trim() }.filter { it.isNotEmpty() })
        setContent { ColdSolTheme { App(this, store, addressBook, history, bip39, injected) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        debugInjectedParts(intent)?.let { injected = it }
    }

    /** Debug builds only: `am start --esa ur_parts p1,p2,...` stands in for the camera in emulator tests. */
    private fun debugInjectedParts(intent: Intent?): List<String>? =
        if (BuildConfig.DEBUG) intent?.getStringArrayExtra("ur_parts")?.toList() else null
}

@Composable
private fun App(activity: FragmentActivity, store: WalletStore, addressBook: AddressBook, history: RecipientHistory, bip39: Bip39, injectedParts: List<String>?) {
    var screen by remember { mutableStateOf<Screen>(if (store.isEmpty) Screen.Welcome else Screen.Tabs(Tab.WALLETS)) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    // Bumped after any change to stored data so screens re-read it.
    var revision by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    // Optional pre-unlocked seed (see UnlockSession); secondsLeft drives the countdown and expiry.
    var session by remember { mutableStateOf<UnlockSession?>(null) }
    var secondsLeft by remember { mutableStateOf(0L) }

    fun lock() { session?.wipe(); session = null }

    // Bumped whenever the app leaves the foreground. Work that started before (a pre-unlock, a signature) and
    // finishes after must not take effect: the user is no longer looking at what it was for.
    var stops by remember { mutableIntStateOf(0) }
    val backgrounded = "The app went to the background while authenticating or signing, so this operation was discarded. Please try again."

    LaunchedEffect(session) {
        val sess = session ?: return@LaunchedEffect
        // Keep the screen on while unlocked: the screen going off stops the activity, which locks.
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try {
            while (sess.isActive) { secondsLeft = (sess.remainingMillis() + 999) / 1000; delay(250) }
            if (session === sess) lock()
        } finally {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    // Leaving the scan / review flow, rejecting, or a request for another wallet ends the pre-unlock at once.
    LaunchedEffect(screen, session) {
        val sess = session ?: return@LaunchedEffect
        if (!screen.keepsUnlocked(sess.walletId)) lock()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) { stops++; lock() } }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer); lock() }
    }

    fun run(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            if (!operation.compareAndSet(false, true)) {
                busy = false
                error = "Another operation is in progress on this device. Finish or cancel it, then try again."
                return@launch
            }
            try { block() }
            catch (e: AuthCancelledException) { error = e.message?.takeIf { it.isNotBlank() }?.let { "Cancelled: $it" } ?: "Authentication cancelled" }
            catch (e: RejectedException) { error = e.message }
            catch (e: SeedStore.UnavailableException) { error = e.message }
            catch (e: Exception) { error = "${e.javaClass.simpleName}: ${e.message}" }
            finally { operation.set(false); busy = false; revision++ }
        }
    }

    val home = { screen = if (store.isEmpty) Screen.Welcome else Screen.Tabs(Tab.WALLETS) }

    /** Tells the user when the seed key could not be put into secure hardware on this device. */
    fun warnIfNoHardware(w: Wallet) {
        val p = w.seedStore.protection()
        if (!p.hardware) error = "Note: the system reports the seed protection of ${w.name} as “${p.label}”, with no confirmed StrongBox or TEE hardware protection. " +
            "An attacker with root access can reach the encryption key more easily. Keep only small amounts here, or use a device with a hardware-backed keystore."
    }

    fun preUnlock(w: Wallet) = run {
        val started = stops
        val decrypt = withContext(Dispatchers.IO) { w.seedStore.decryptCipher() }
        val cipher = activity.authenticate(decrypt, "Unlock in advance · ${w.name}", "Sign within 3 minutes without authenticating again", w.pinOnly)
        val seed = withContext(Dispatchers.Default) { store.loadSeed(w, cipher) }
        lock()
        if (stops != started) { seed.fill(0); throw RejectedException(backgrounded) }
        // Left the scan tab meanwhile: the seed would not be wanted there.
        if (screen != Screen.Tabs(Tab.SCAN)) { seed.fill(0); return@run }
        session = UnlockSession(w.id, seed, SystemClock::elapsedRealtime)
    }

    /** A new key and its unlocked cipher; the key is removed again when the prompt is cancelled. */
    suspend fun newKey(seeds: SeedStore, pinOnly: Boolean, title: String, subtitle: String? = null): Pair<SeedStore.PendingKey, Cipher> {
        // Keystore (StrongBox) key generation can take a second: keep it off the main thread.
        val pending = withContext(Dispatchers.IO) { seeds.newEncryptCipher(pinOnly) }
        try { return pending to activity.authenticate(pending.cipher, title, subtitle, pinOnly) }
        catch (e: Throwable) { runCatching { seeds.discard(pending) }; throw e }
    }

    fun onScanned(ur: UR) {
        try {
            if (ur.type != KeystoneUr.TYPE_SOL_SIGN_REQUEST) throw RejectedException("Unsupported QR code type: ${ur.type}")
            val req = KeystoneUr.decodeSignRequest(ur.cborBytes)
            val fp = req.sourceFingerprint ?: throw RejectedException("The request has no master fingerprint. Refusing to sign")
            val wallet = store.byFingerprint(fp)
                ?: throw RejectedException("There is no wallet with master fingerprint ${fp.toHex()} on this device. The request comes from another device connected in Solflare, or the wallet was deleted.")
            val ownLabels = store.wallets.flatMap { w -> w.accounts.map { it.address to "${w.name} ${it.label}" } }.toMap()
            val review = SignLogic.review(req, wallet.fingerprint, wallet.accounts, ownLabels, addressBook.all(), history.all())
            screen = Screen.ReviewRequest(wallet.id, req, review)
        } catch (e: RejectedException) {
            error = e.message; home()
        } catch (e: Exception) {
            error = "Cannot parse the signing request: ${e.message}"; home()
        } catch (e: OutOfMemoryError) {
            // Last line of defence for hostile input: CborGuard should already have rejected it.
            error = "The signing request is abnormal (too large) and was refused"; home()
        }
    }

    LaunchedEffect(injectedParts) {
        if (injectedParts == null || store.isEmpty) return@LaunchedEffect
        val session = UrSession(SCAN_TYPES, MAX_REQUEST_BYTES)
        val done = injectedParts.asSequence().map { session.receive(it) }.firstOrNull { it is UrSession.Step.Done } as UrSession.Step.Done?
        done?.ur?.let(::onScanned)
    }

    BackHandler(enabled = screen != Screen.Tabs(Tab.WALLETS) && screen != Screen.Welcome) {
        screen = when (val s = screen) {
            is Screen.Connect -> Screen.Wallet(s.id)
            is Screen.WalletSettings -> Screen.Wallet(s.id)
            is Screen.AccountDetail -> Screen.Wallet(s.id)
            else -> if (store.isEmpty) Screen.Welcome else Screen.Tabs(Tab.WALLETS)
        }
    }

    // Surface (not a plain Box) so Text picks up onBackground as its default content colour.
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground) {
        revision.let { } // read so stored-data changes recompose
        when (val s = screen) {
            Screen.Welcome -> WelcomeScreen(onImport = { screen = Screen.Import }, onGenerate = { screen = Screen.Generate })
            Screen.AddWallet -> WelcomeScreen(onImport = { screen = Screen.Import }, onGenerate = { screen = Screen.Generate }, onBack = home)
            Screen.Import -> ImportScreen(bip39, onBack = home) { screen = Screen.Configure(it) }
            Screen.Generate -> GenerateScreen(bip39, onBack = home) { screen = Screen.Configure(it) }
            is Screen.Configure -> ConfigureScreen(s.words, store.defaultName(), onBack = home) { passphrase, scheme, pinOnly, name ->
                run {
                    val keyguard = activity.getSystemService(KeyguardManager::class.java)
                    if (!keyguard.isDeviceSecure) throw RejectedException("Set a screen lock (PIN) in the system settings before saving a wallet.")
                    val seed = withContext(Dispatchers.Default) { Bip39.toSeed(s.words, passphrase) }
                    try {
                        val existing = store.duplicateOf(seed)
                        if (existing != null) {
                            // Same seed: only a wallet whose key is gone for good is written again, in place.
                            if (!withContext(Dispatchers.IO) { existing.seedStore.isLost() })
                                throw RejectedException("These recovery words (with this BIP39 passphrase) are already imported: ${existing.name}")
                            lock()
                            val (pending, cipher) = newKey(existing.seedStore, pinOnly, "Repair wallet", existing.name)
                            withContext(Dispatchers.Default) {
                                store.rekey(existing, pending, cipher, seed, pinOnly)
                                // Found by its 4-byte fingerprint only: the shown addresses must come from this seed.
                                store.verifyCache(existing, seed)
                            }
                            screen = Screen.Wallet(existing.id)
                            store.find(existing.id)?.let(::warnIfNoHardware)
                            error = listOfNotNull("The existing wallet “${existing.name}” was repaired. Its name and derivation path (${existing.scheme.label}) are unchanged and it can sign again.", error).joinToString("\n\n")
                        } else {
                            val id = store.newId()
                            val (pending, cipher) = newKey(store.seedStore(id), pinOnly, "Encrypt and save wallet")
                            withContext(Dispatchers.Default) { store.create(id, name, pending, cipher, seed, scheme, pinOnly) }
                            screen = Screen.Wallet(id)
                            store.find(id)?.let(::warnIfNoHardware)
                        }
                    } finally {
                        seed.fill(0)
                    }
                }
            }
            is Screen.Tabs -> Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f)) {
                    when (s.tab) {
                        Tab.WALLETS -> WalletsTab(store.wallets, store.damaged, onOpen = { screen = Screen.Wallet(it.id) }, onAdd = { screen = Screen.AddWallet }, onDamaged = { screen = Screen.Damaged })
                        Tab.SCAN -> ScanTab(
                            wallets = store.wallets,
                            unlocked = session?.takeIf { it.isActive }?.let { sess -> UnlockState(store.find(sess.walletId)?.name ?: "", secondsLeft) },
                            onUnlock = ::preUnlock,
                            onLock = ::lock,
                            onScanned = ::onScanned,
                            onError = { error = it; home() },
                        )
                        Tab.SETTINGS -> SettingsTab(store.wallets, addressBook.size, history.size,
                            onClearAddressBook = { if (!addressBook.clear()) error = NOT_CLEARED; revision++ }, onClearHistory = { if (!history.clear()) error = NOT_CLEARED; revision++ })
                    }
                }
                TabBar(s.tab) { screen = Screen.Tabs(it) }
            }
            is Screen.Wallet -> store.find(s.id)?.let { w ->
                WalletScreen(
                    w,
                    onBack = home,
                    onConnect = { screen = Screen.Connect(w.id) },
                    onAccount = { screen = Screen.AccountDetail(w.id, it.index) },
                    onSettings = { screen = Screen.WalletSettings(w.id) },
                )
            } ?: home()
            is Screen.AccountDetail -> store.find(s.id)?.let { w ->
                w.accounts.getOrNull(s.index)?.let { a -> AccountScreen(w, a, onBack = { screen = Screen.Wallet(w.id) }) }
            } ?: home()
            is Screen.Connect -> store.find(s.id)?.let { w -> ConnectScreen(w, onBack = { screen = Screen.Wallet(w.id) }) } ?: home()
            is Screen.WalletSettings -> store.find(s.id)?.let { w ->
                WalletSettingsScreen(
                    wallet = w,
                    onBack = { screen = Screen.Wallet(w.id) },
                    onRename = { name -> run { store.rename(w.id, name) } },
                    onChangeScheme = { scheme ->
                        run {
                            val decrypt = withContext(Dispatchers.IO) { w.seedStore.decryptCipher() }
                            val cipher = activity.authenticate(decrypt, "Change derivation path", w.name, w.pinOnly)
                            withContext(Dispatchers.Default) { store.changeScheme(w, cipher, scheme) }
                            screen = Screen.Wallet(w.id)
                        }
                    },
                    onChangeAuth = { pinOnly ->
                        run {
                            lock()
                            val decrypt = withContext(Dispatchers.IO) { w.seedStore.decryptCipher() }
                            val current = activity.authenticate(decrypt, "Verify your current identity", w.name, w.pinOnly)
                            val seed = store.loadSeed(w, current)
                            try {
                                val (pending, cipher) = newKey(w.seedStore, pinOnly, if (pinOnly) "Confirm with the screen lock" else "Confirm the new unlock method", w.name)
                                withContext(Dispatchers.Default) { store.rekey(w, pending, cipher, seed, pinOnly) }
                            } finally {
                                seed.fill(0)
                            }
                            screen = Screen.Wallet(w.id)
                            store.find(w.id)?.let(::warnIfNoHardware)
                        }
                    },
                    onDelete = {
                        run {
                            // Only a seed that can never be decrypted again (missing file or key, key invalidated by
                            // removing the screen lock) is deleted without a prompt; any other error stops the deletion.
                            lock()
                            val cipher = withContext(Dispatchers.IO) {
                                try { w.seedStore.decryptCipher() } catch (e: SeedStore.UnavailableException) { null }
                            }
                            if (cipher != null) activity.authenticate(cipher, "Delete wallet", w.name, w.pinOnly)
                            store.delete(w.id)
                            home()
                        }
                    },
                )
            } ?: home()
            is Screen.ReviewRequest -> {
                val w = store.find(s.walletId)
                // Keyed by request so a risk acknowledgement or manual recipient match never carries over to another request.
                val pre = session?.takeIf { it.isActive && screen.keepsUnlocked(it.walletId) }
                if (w == null) home() else key(s.request) { ReviewScreen(s.review, w.name, preUnlocked = pre != null, onReject = home, onSign = { manual ->
                    run {
                        val started = stops
                        val sign = { seed: ByteArray ->
                            // The review used cached public keys (own accounts, look-alike checks): refuse if they no
                            // longer match the seed. The cache is repaired; the request must be scanned again.
                            if (!store.verifyCache(w, seed)) throw RejectedException("The public keys stored on this device did not match the seed and were rebuilt from it. Scan the signing request again, and check the addresses in Solflare.")
                            SignLogic.sign(seed, s.review.account, s.request.signData)
                        }
                        // A pre-unlocked seed signs once and is wiped; if it expired meanwhile, fall back to the prompt.
                        val presigned = pre?.let { p -> withContext(Dispatchers.Default) { p.consume(sign) } }
                        if (pre != null) lock()
                        val sig = if (presigned != null) presigned else {
                            val decrypt = withContext(Dispatchers.IO) { w.seedStore.decryptCipher() }
                            val cipher = activity.authenticate(decrypt, "Sign · ${w.name}", s.review.account.address, w.pinOnly)
                            withContext(Dispatchers.Default) { store.withSeed(w, cipher, sign) }
                        }
                        // Rejected, left or backgrounded meanwhile: the signature is discarded, never shown.
                        if (stops != started || screen !== s) throw RejectedException(backgrounded)
                        (s.review as? Review.Transaction)?.let { t ->
                            val own = store.wallets.flatMap { x -> x.accounts.map { it.address } }.toSet()
                            val saved = addressBook.remember(t.summary.verifiedAtas + manual) and
                                history.remember((t.summary.recipients + manual.values.map { it.owner }).filter { it !in own })
                            if (!saved) error = "The recipient records could not be saved (this signature is not affected)"
                        }
                        screen = Screen.Signed(UR(KeystoneUr.TYPE_SOL_SIGNATURE, KeystoneUr.encodeSignature(s.request.requestId, sig)))
                    }
                }) }
            }
            Screen.Damaged -> DamagedScreen(store.damaged, onBack = home) { record ->
                run {
                    lock()
                    val seeds = store.seedStore(record.id)
                    val cipher = withContext(Dispatchers.IO) {
                        try { seeds.decryptCipher() } catch (e: SeedStore.UnavailableException) { null }
                    }
                    // The stored setting may be part of the damage: ask the Keystore which prompt the key accepts.
                    if (cipher != null) activity.authenticate(cipher, "Remove damaged records", record.name, seeds.keyIsPinOnly() ?: true)
                    store.delete(record.id)
                    if (store.damaged.isEmpty()) home()
                }
            }
            is Screen.Signed -> SignatureScreen(s.ur, onDone = home)
        }
    }

    error?.let { msg ->
        AlertDialog(
            onDismissRequest = { error = null },
            confirmButton = { TextButton(onClick = { error = null }) { Text("OK") } },
            title = { Text("Notice") },
            text = { Text(msg) },
        )
    }
}
