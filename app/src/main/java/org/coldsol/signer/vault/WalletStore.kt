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

/** Detects accidental damage to a wallet's stored public record. Not a seal: whoever can rewrite app data can recompute it. */
internal fun recordChecksum(vararg parts: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(parts.joinToString("|").toByteArray()).toHex()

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

/** A recorded wallet that cannot be shown, see [WalletStore.damaged]. */
class DamagedRecord(val id: String, val name: String)

/**
 * All wallets on this device. Public, non-secret data (fingerprint, scheme, public keys) is cached
 * in preferences so lists and connect QRs can be shown without unlocking any seed.
 *
 * One instance per process ([get]): start-up repair runs once, before anything is written, and every write holds the
 * same lock, so a repair can never take a wallet that is just being saved for an interrupted one.
 */
class WalletStore private constructor(private val context: Context) {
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

    /**
     * Wallets that cannot be shown: unreadable or damaged record, missing seed file, or a seed file without any record
     * (Android opens a damaged settings file as an empty one). Nothing is deleted.
     */
    val damaged: List<DamagedRecord> get() = ids().filter { id -> wallets.none { it.id == id } }
        .map { DamagedRecord(it, prefs.all["$it.name"] as? String ?: it) } + unrecorded().map { DamagedRecord(it, "Unknown wallet (record lost)") }

    /** Seed files the index does not know, except those of an operation that is still running or waits for repair. */
    private fun unrecorded(): List<String> =
        StoreRepair.unrecorded(context.noBackupFilesDir.list()?.toList().orEmpty(), ids(), Journal.entries(journal).map { it.id })

    val isEmpty: Boolean get() = wallets.isEmpty() && damaged.isEmpty()

    fun find(id: String): Wallet? = wallets.firstOrNull { it.id == id }

    private fun read(id: String): Wallet? {
        val fp = prefs.getString("$id.fp", null) ?: return null
        val schemeName = prefs.getString("$id.scheme", PathScheme.BIP44_CHANGE.name)!!
        val stored = prefs.getString("$id.pubkeys", "")!!
        // Wallets saved before 0.6.3 have no checksum yet; it is added the next time they sign (see verifyCache).
        prefs.getString("$id.sum", null)?.let { if (it != recordChecksum(id, fp, schemeName, stored)) return null }
        val fingerprint = runCatching { fp.hexToBytes() }.getOrNull()?.takeIf { it.size == 4 } ?: return null
        val scheme = PathScheme.entries.firstOrNull { it.name == schemeName } ?: return null
        val accounts = parseAccounts(scheme, stored) ?: return null
        return Wallet(
            id = id,
            name = prefs.getString("$id.name", id)!!,
            fingerprint = fingerprint,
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

    /** An id no wallet, seed file or unfinished operation uses: a reused one would overwrite another wallet's seed. */
    fun newId(): String {
        val pending = Journal.entries(journal).map { it.id }.toSet()
        return freshId({ ByteArray(4).also { SecureRandom().nextBytes(it) }.toHex() }) { it in ids() || it in pending || seedStore(it).exists() }
    }

    fun defaultName(): String = freeName(ids().size + 1, prefs.all.filterKeys { it.endsWith(".name") }.values)

    fun seedStore(id: String): SeedStore =
        // "w0" is always the legacy wallet, also when its record is damaged.
        if (id == "w0" || prefs.getBoolean("$id.legacy", false)) SeedStore.legacy(context) else SeedStore.forWallet(context, id)

    /**
     * Encrypts the seed with an authenticated cipher from [SeedStore.newEncryptCipher] and records the wallet.
     * Journalled before the seed is written: an interrupted create is wiped at the next start (see [StoreRepair]).
     */
    @Synchronized fun create(id: String, name: String, pending: SeedStore.PendingKey, authenticatedCipher: Cipher, seed: ByteArray, scheme: PathScheme, pinOnly: Boolean) {
        val entry = Journal.Entry(Journal.Op.CREATE, id, Journal.generation(prefs, KEY_IDS))
        Journal.add(journal, entry)
        seedStore(id).save(pending, authenticatedCipher, seed)
        try {
            val accounts = AccountDeriver.derive(seed, scheme)
            prefs.commitOrRestore {
                putString("$id.name", name)
                putKeys(id, Fingerprint.master(seed), scheme, accounts)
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

    private fun SharedPreferences.Editor.putKeys(id: String, fp: ByteArray, scheme: PathScheme, accounts: List<Account>) {
        val keys = accounts.joinToString(",") { it.publicKey.toHex() }
        putString("$id.fp", fp.toHex()); putString("$id.scheme", scheme.name); putString("$id.pubkeys", keys)
        putString("$id.sum", recordChecksum(id, fp.toHex(), scheme.name, keys))
    }

    @Synchronized fun rename(id: String, name: String) { prefs.commitOrRestore { putString("$id.name", name) }; cache = null }

    /** Re-derives the public keys for a different path scheme. */
    fun changeScheme(wallet: Wallet, authenticatedCipher: Cipher, scheme: PathScheme) = withSeed(wallet, authenticatedCipher) { seed ->
        val accounts = AccountDeriver.derive(seed, scheme)
        synchronized(this) {
            prefs.commitOrRestore { putKeys(wallet.id, Fingerprint.master(seed), scheme, accounts) }
            cache = null
        }
    }

    /** Re-encrypts an already decrypted seed under a new key with different authentication rules. */
    @Synchronized fun rekey(wallet: Wallet, pending: SeedStore.PendingKey, authenticatedCipher: Cipher, seed: ByteArray, pinOnly: Boolean) {
        check(wallet.id in ids()) { "The wallet was already deleted" }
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
    @Synchronized fun verifyCache(wallet: Wallet, seed: ByteArray): Boolean {
        val fp = Fingerprint.master(seed)
        val derived = AccountDeriver.derive(seed, wallet.scheme)
        val cached = wallet.accounts
        val ok = fp.contentEquals(wallet.fingerprint) && cached.size <= derived.size &&
            cached.indices.all { cached[it].publicKey.contentEquals(derived[it].publicKey) }
        if (ok && cached.size == derived.size && prefs.contains("${wallet.id}.sum")) return true
        prefs.commitOrRestore { putKeys(wallet.id, fp, wallet.scheme, derived) }
        cache = null
        return ok
    }

    /** Removes a wallet or a damaged record, with its encrypted seed and key. */
    @Synchronized fun delete(id: String) {
        val seeds = seedStore(id) // before its record, which says where the seed is, is gone
        // Forget the wallet first: if that write fails nothing is lost and the wallet stays usable.
        // Journalled first, so a delete interrupted after the index write is finished at the next start.
        val entry = Journal.Entry(Journal.Op.DELETE, id, Journal.generation(prefs, KEY_IDS))
        Journal.add(journal, entry)
        val gone = prefs.all.keys.filter { it.startsWith("$id.") }
        try {
            prefs.commitOrRestore { gone.forEach { remove(it) }; putString(KEY_IDS, (ids() - id).joinToString(",")) }
        } catch (e: StorageException) {
            Journal.remove(journal, entry)
            throw e
        }
        cache = null
        seeds.wipe()
        // The journal entry stays until the delete is complete on disk; the next start retries what is left.
        if (finishDelete(id)) Journal.remove(journal, entry)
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
        @Volatile private var instance: WalletStore? = null

        fun get(context: Context): WalletStore =
            instance ?: synchronized(this) { instance ?: WalletStore(context.applicationContext).also { instance = it } }

        /** Null when any stored key is not 32 bytes of hex. An empty list is valid: it is filled at the next signature. */
        internal fun parseAccounts(scheme: PathScheme, stored: String): List<Account>? = runCatching {
            stored.split(",").filter { it.isNotEmpty() }.mapIndexed { i, hex ->
                Account(i, scheme.path(i), hex.hexToBytes().also { require(it.size == 32) })
            }
        }.getOrNull()

        /** "Wallet n" with the first n from [from] on that is not taken: the name tells wallets apart when signing. */
        internal fun freeName(from: Int, taken: Collection<Any?>): String =
            generateSequence(from) { it + 1 }.map { "Wallet $it" }.first { it !in taken }

        internal fun freshId(next: () -> String, taken: (String) -> Boolean): String = generateSequence(next).first { !taken(it) }
    }
}
