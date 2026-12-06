package org.coldsol.signer.vault

import android.content.Context
import android.content.SharedPreferences
import org.coldsol.signer.crypto.Fingerprint
import org.coldsol.signer.crypto.hexToBytes
import org.coldsol.signer.crypto.toHex
import java.security.SecureRandom
import javax.crypto.Cipher

/** A settings write did not reach the disk: whatever depended on it is reported as failed, never as done. */
class StorageException(message: String) : IllegalStateException(message)

/** One imported seed. Only public data lives here; the seed itself stays encrypted in [seedStore]. */
class Wallet(
    val id: String,
    val name: String,
    val fingerprint: ByteArray,
    val scheme: PathScheme,
    val accounts: List<Account>,
    val pinOnly: Boolean,
    val strongBox: Boolean,
    val seedStore: SeedStore,
)

/**
 * All wallets on this device. Public, non-secret data (fingerprint, scheme, public keys) is cached
 * in preferences so lists and connect QRs can be shown without unlocking any seed.
 */
class WalletStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("wallets", Context.MODE_PRIVATE)
    private val journal = context.getSharedPreferences("wallet_journal", Context.MODE_PRIVATE)

    /** Parsed wallets, rebuilt only after a change: screens read this on every recomposition. */
    @Volatile private var cache: List<Wallet>? = null

    init {
        migrateSingleWallet()
        repair()
        reconcileAuthModes()
    }

    /** Records whose seed file is missing are skipped, never deleted: see [StoreRepair]. */
    val wallets: List<Wallet> get() = cache ?: ids().filter { seedStore(it).exists() }.mapNotNull(::read).also { cache = it }

    val isEmpty: Boolean get() = wallets.isEmpty()

    fun find(id: String): Wallet? = wallets.firstOrNull { it.id == id }

    private fun read(id: String): Wallet? {
        val fp = prefs.getString("$id.fp", null) ?: return null
        val scheme = PathScheme.valueOf(prefs.getString("$id.scheme", PathScheme.BIP44_CHANGE.name)!!)
        val accounts = prefs.getString("$id.pubkeys", "")!!.split(",").filter { it.isNotEmpty() }
            .mapIndexed { i, hex -> Account(i, scheme.path(i), hex.hexToBytes()) }
        return Wallet(
            id = id,
            name = prefs.getString("$id.name", id)!!,
            fingerprint = fp.hexToBytes(),
            scheme = scheme,
            accounts = accounts,
            pinOnly = prefs.getBoolean("$id.pin_only", false),
            strongBox = prefs.getBoolean("$id.strongbox", false),
            seedStore = seedStore(id),
        )
    }

    fun byFingerprint(fp: ByteArray): Wallet? = wallets.firstOrNull { it.fingerprint.contentEquals(fp) }

    /** Wallet that already holds this seed (same mnemonic and passphrase), if any. */
    fun duplicateOf(seed: ByteArray): Wallet? = byFingerprint(Fingerprint.master(seed))

    fun newId(): String = ByteArray(4).also { SecureRandom().nextBytes(it) }.toHex()

    fun defaultName(): String = "钱包 ${ids().size + 1}"

    fun seedStore(id: String): SeedStore =
        if (prefs.getBoolean("$id.legacy", false)) SeedStore.legacy(context) else SeedStore.forWallet(context, id)

    /** Encrypts the seed with an authenticated cipher from [SeedStore.newEncryptCipher] and records the wallet. */
    /** Journalled before the seed is written: an interrupted create is wiped at the next start (see [StoreRepair]). */
    fun create(id: String, name: String, pending: SeedStore.PendingKey, authenticatedCipher: Cipher, seed: ByteArray, scheme: PathScheme, pinOnly: Boolean) {
        val entry = Journal.Entry(Journal.Op.CREATE, id, Journal.generation(prefs, KEY_IDS))
        Journal.add(journal, entry)
        seedStore(id).save(pending, authenticatedCipher, seed)
        try {
            val accounts = AccountDeriver.derive(seed, scheme)
            prefs.commitOrRestore {
                putString("$id.name", name)
                putString("$id.fp", Fingerprint.master(seed).toHex())
                putString("$id.scheme", scheme.name)
                putString("$id.pubkeys", accounts.joinToString(",") { it.publicKey.toHex() })
                putBoolean("$id.strongbox", pending.strongBox)
                putBoolean("$id.pin_only", pinOnly)
                putString(KEY_IDS, (ids() + id).joinToString(","))
            }
        } catch (e: StorageException) {
            // The wallet is not recorded: remove its encrypted seed and key rather than leave them orphaned.
            seedStore(id).wipe()
            Journal.remove(journal, entry)
            throw e
        }
        Journal.remove(journal, entry)
        cache = null
    }

    fun rename(id: String, name: String) { prefs.commitOrRestore { putString("$id.name", name) }; cache = null }

    /** Re-derives the public keys for a different path scheme. */
    fun changeScheme(wallet: Wallet, authenticatedCipher: Cipher, scheme: PathScheme) = withSeed(wallet, authenticatedCipher) { seed ->
        prefs.commitOrRestore {
            putString("${wallet.id}.scheme", scheme.name)
            putString("${wallet.id}.pubkeys", AccountDeriver.derive(seed, scheme).joinToString(",") { it.publicKey.toHex() })
        }
        cache = null
    }

    /** Re-encrypts an already decrypted seed under a new key with different authentication rules. */
    fun rekey(wallet: Wallet, pending: SeedStore.PendingKey, authenticatedCipher: Cipher, seed: ByteArray, pinOnly: Boolean) {
        wallet.seedStore.save(pending, authenticatedCipher, seed)
        // The new key is already in use: on a failed write, correct the restored setting from the Keystore.
        try { prefs.commitOrRestore { putBoolean("${wallet.id}.strongbox", pending.strongBox).putBoolean("${wallet.id}.pin_only", pinOnly) } }
        catch (e: StorageException) { reconcileAuthModes(); cache = null; throw e }
        cache = null
    }

    fun loadSeed(wallet: Wallet, authenticatedCipher: Cipher): ByteArray = wallet.seedStore.load(authenticatedCipher)

    fun <T> withSeed(wallet: Wallet, authenticatedCipher: Cipher, block: (ByteArray) -> T): T {
        val seed = wallet.seedStore.load(authenticatedCipher)
        try { return block(seed) } finally { seed.fill(0) }
    }

    /**
     * The cached public data (fingerprint and account public keys, which give the own-account list, receive
     * addresses and the connect QR) re-derived from the decrypted seed. A cache that is a correct prefix of the
     * derived list (an old version kept fewer accounts) is extended silently; any other mismatch rewrites the cache
     * from the seed and returns false, so a corrupted cache can never stay in use unnoticed.
     */
    fun verifyCache(wallet: Wallet, seed: ByteArray): Boolean {
        val fp = Fingerprint.master(seed)
        val derived = AccountDeriver.derive(seed, wallet.scheme)
        val cached = wallet.accounts
        val ok = fp.contentEquals(wallet.fingerprint) && cached.size <= derived.size &&
            cached.indices.all { cached[it].publicKey.contentEquals(derived[it].publicKey) }
        if (ok && cached.size == derived.size) return true
        prefs.commitOrRestore {
            putString("${wallet.id}.fp", fp.toHex())
            putString("${wallet.id}.pubkeys", derived.joinToString(",") { it.publicKey.toHex() })
        }
        cache = null
        return ok
    }

    fun delete(wallet: Wallet) {
        // Forget the wallet first: if that write fails nothing is lost and the wallet stays usable.
        // Journalled first, so a delete interrupted after the index write is finished at the next start.
        val entry = Journal.Entry(Journal.Op.DELETE, wallet.id, Journal.generation(prefs, KEY_IDS))
        Journal.add(journal, entry)
        val gone = prefs.all.keys.filter { it.startsWith("${wallet.id}.") }
        try {
            prefs.commitOrRestore { gone.forEach { remove(it) }; putString(KEY_IDS, (ids() - wallet.id).joinToString(",")) }
        } catch (e: StorageException) {
            Journal.remove(journal, entry)
            throw e
        }
        cache = null
        wallet.seedStore.wipe()
        // The journal entry stays until the delete is complete on disk; the next start retries what is left.
        if (finishDelete(wallet.id)) Journal.remove(journal, entry)
    }

    /**
     * Re-keying writes the new seed file first and the "PIN only" setting second; if the app dies in between the
     * setting is stale. The Keystore key is the truth, so correct the setting from it at start-up.
     */
    private fun reconcileAuthModes() {
        for (id in ids()) {
            val actual = seedStore(id).keyIsPinOnly() ?: continue
            if (prefs.getBoolean("$id.pin_only", false) != actual) prefs.edit().putBoolean("$id.pin_only", actual).commit()
        }
    }

    /** A leftover version 0.1 record would bring the legacy wallet back: it must be cleared on disk. */
    private fun finishDelete(id: String): Boolean = id != "w0" ||
        runCatching { context.getSharedPreferences("vault", Context.MODE_PRIVATE).edit().clear().commit() }.getOrDefault(false)

    /** See [StoreRepair]: runs before anything reads the wallet list. */
    private fun repair() {
        val dir = context.noBackupFilesDir
        val storage = object : RepairStorage {
            override val prefs = this@WalletStore.prefs
            override val journal = this@WalletStore.journal
            override fun seedFiles() = dir.list()?.toList()
            override fun wipe(id: String) = (if (id == "w0") SeedStore.legacy(context) else SeedStore.forWallet(context, id)).wipe()
            override fun wipeTemp(name: String) = SeedStore.wipeFile(java.io.File(dir, name))
            override fun finishDelete(id: String) = this@WalletStore.finishDelete(id)
        }
        if (StoreRepair.run(storage, KEY_IDS)) cache = null
    }

    private fun ids(): List<String> = prefs.getString(KEY_IDS, "")!!.split(",").filter { it.isNotEmpty() }

    /**
     * Version 0.1 kept a single wallet in the "vault" preferences with "seed.enc". Register it as the
     * first wallet without touching its encrypted file or Keystore keys, then drop the old preferences.
     */
    private fun migrateSingleWallet() =
        StoreRepair.migrateLegacy(prefs, context.getSharedPreferences("vault", Context.MODE_PRIVATE), KEY_IDS, journal)

    companion object {
        private const val KEY_IDS = "ids"
    }
}
