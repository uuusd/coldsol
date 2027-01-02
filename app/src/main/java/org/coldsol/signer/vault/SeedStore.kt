package org.coldsol.signer.vault

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

/**
 * Keeps the BIP39 seed encrypted with an AES-256-GCM key that lives in the Android Keystore
 * (StrongBox when available). Every use of the key requires a fresh authentication, so each
 * [Cipher] returned here must be passed through BiometricPrompt before use.
 *
 * Keys live in two alternating slots. Re-keying (e.g. switching to PIN-only) creates the new key
 * in the unused slot and only deletes the old one after the new ciphertext is on disk, so a
 * cancelled prompt halfway through can never leave the seed unreadable.
 *
 * Each wallet has its own file and key aliases. The first (pre multi-wallet) wallet keeps the
 * original names, "seed.enc" and "coldsol-seed-key-<slot>", so upgrading never moves its data.
 *
 * File layout: [version=2][slot][ivLen][iv][ciphertext]
 */
class SeedStore(context: Context, fileName: String, private val aliasPrefix: String) {
    private val file = File(context.noBackupFilesDir, fileName)

    class PendingKey(val cipher: Cipher, val slot: Int, val strongBox: Boolean)

    /** The seed can never be decrypted again: its file or Keystore key is missing or the file is unreadable. */
    class UnavailableException(message: String) : IllegalStateException(message)

    fun exists(): Boolean = file.exists()

    /** Creates a key in the unused slot and returns a cipher ready to encrypt (after authentication). */
    fun newEncryptCipher(pinOnly: Boolean): PendingKey {
        val slot = unusedSlot(::currentSlot)
        keyStore().deleteEntry(alias(slot))
        val (key, strongBox) = generateKey(alias(slot), pinOnly)
        return PendingKey(Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }, slot, strongBox)
    }

    /** Removes a key from [newEncryptCipher] that will not be used, e.g. because the prompt was cancelled. */
    fun discard(pending: PendingKey) {
        if (runCatching { currentSlot() }.getOrNull() != pending.slot) keyStore().deleteEntry(alias(pending.slot))
    }

    fun save(pending: PendingKey, authenticatedCipher: Cipher, seed: ByteArray) {
        // The file must never be rewritten under the slot it already uses: its key would be deleted below.
        check(runCatching { currentSlot() }.getOrNull() != pending.slot) { "The key slot has changed, so the operation was not completed. Please try again" }
        val ct = authenticatedCipher.doFinal(seed)
        val iv = authenticatedCipher.iv
        val tmp = File(file.parentFile, file.name + ".tmp")
        // Flush the new ciphertext, the rename and the directory entry to storage before the old key is
        // deleted: after a power cut there is always one complete ciphertext whose key still exists.
        FileOutputStream(tmp).use { out ->
            out.write(byteArrayOf(VERSION, pending.slot.toByte(), iv.size.toByte()) + iv + ct)
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) throw IllegalStateException("The seed file could not be written")
        syncDirectory(file.parentFile!!)
        keyStore().deleteEntry(alias(1 - pending.slot))
    }

    fun decryptCipher(): Cipher {
        val blob = readBlob()
        try {
            val key = keyStore().getKey(alias(blob[1].toInt()), null) as? SecretKey ?: throw UnavailableException(KEY_GONE)
            return Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 3, blob[2].toInt()))
            }
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw UnavailableException(KEY_GONE)
        } catch (e: UnrecoverableKeyException) {
            // getKey() reports an invalidated key like this, without a cause. With a cause it is a Keystore failure
            // that may be temporary.
            if (e.cause == null || e.cause is KeyPermanentlyInvalidatedException) throw UnavailableException(KEY_GONE)
            throw e
        }
    }

    /** The seed can never be decrypted again; false when that is not certain. */
    fun isLost(): Boolean = try { decryptCipher(); false } catch (_: UnavailableException) { true } catch (_: Exception) { false }

    fun load(authenticatedCipher: Cipher): ByteArray {
        val blob = readBlob()
        val start = 3 + blob[2].toInt()
        return try { authenticatedCipher.doFinal(blob, start, blob.size - start) }
        catch (e: AEADBadTagException) { throw UnavailableException("The encrypted seed file is damaged and cannot be decrypted. Delete this wallet in its settings, then import the recovery words again.") }
    }

    fun wipe() {
        wipeFile(file)
        wipeFile(File(file.parentFile, file.name + ".tmp"))
        keyStore().run { deleteEntry(alias(0)); deleteEntry(alias(1)) }
    }

    /**
     * Whether the key currently protecting the seed accepts only the device credential, read from the Keystore
     * itself, or null when it cannot be read. This is the ground truth when the stored setting disagrees (e.g. a
     * power cut between re-keying and saving the setting).
     */
    fun keyIsPinOnly(): Boolean? = runCatching {
        val key = keyStore().getKey(alias(currentSlot()), null) as SecretKey
        val info = SecretKeyFactory.getInstance(key.algorithm, "AndroidKeyStore").getKeySpec(key, KeyInfo::class.java) as KeyInfo
        info.userAuthenticationType == KeyProperties.AUTH_DEVICE_CREDENTIAL
    }.getOrNull()

    enum class Protection(val label: String, val hardware: Boolean) {
        STRONGBOX("encrypted by the StrongBox secure element", true),
        TEE("encrypted in the TEE (trusted execution environment)", true),
        SOFTWARE("encrypted by a software keystore (no hardware protection)", false),
        UNKNOWN("security level of the encryption key unknown", false),
    }

    /**
     * Where the key protecting the seed really lives, as the Keystore reports it (not what was asked for at
     * creation). Android 12+ reports StrongBox / TEE / software; Android 11 only whether it is in secure hardware.
     */
    fun protection(): Protection = runCatching {
        val key = keyStore().getKey(alias(currentSlot()), null) as SecretKey
        val info = SecretKeyFactory.getInstance(key.algorithm, "AndroidKeyStore").getKeySpec(key, KeyInfo::class.java) as KeyInfo
        if (android.os.Build.VERSION.SDK_INT >= 31) when (info.securityLevel) {
            KeyProperties.SECURITY_LEVEL_STRONGBOX -> Protection.STRONGBOX
            KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> Protection.TEE
            KeyProperties.SECURITY_LEVEL_SOFTWARE -> Protection.SOFTWARE
            else -> Protection.UNKNOWN
        } else {
            @Suppress("DEPRECATION")
            if (info.isInsideSecureHardware) Protection.TEE else Protection.SOFTWARE
        }
    }.getOrDefault(Protection.UNKNOWN)

    private fun syncDirectory(dir: File) {
        val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
        try { Os.fsync(fd) } finally { Os.close(fd) }
    }

    private fun currentSlot(): Int = readBlob()[1].toInt()

    private fun readBlob(): ByteArray {
        if (!file.exists()) throw UnavailableException("The seed file does not exist")
        val blob = file.readBytes()
        if (!wellFormed(blob)) throw UnavailableException("The encrypted seed file is damaged and this wallet can no longer sign. Import the recovery words again to repair it automatically.")
        return blob
    }

    private fun generateKey(alias: String, pinOnly: Boolean): Pair<SecretKey, Boolean> {
        val authenticators = if (pinOnly) KeyProperties.AUTH_DEVICE_CREDENTIAL
        else KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL

        fun spec(strongBox: Boolean) = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setUserAuthenticationParameters(0, authenticators)
            .setInvalidatedByBiometricEnrollment(false)
            .setUnlockedDeviceRequired(true)
            .setIsStrongBoxBacked(strongBox)
            .build()

        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        return try {
            gen.init(spec(true))
            gen.generateKey() to true
        } catch (e: StrongBoxUnavailableException) {
            gen.init(spec(false))
            gen.generateKey() to false
        }
    }

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun alias(slot: Int) = "$aliasPrefix-$slot"

    companion object {
        private const val KEY_GONE = "The system key is no longer valid (the screen lock may have been removed) and this wallet can no longer sign. Import the recovery words again to repair it automatically."
        private const val VERSION: Byte = 2
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

        fun legacy(context: Context) = SeedStore(context, "seed.enc", "coldsol-seed-key")
        /**
         * The exact layout [save] writes: a 12-byte IV, the 64-byte seed and a 16-byte tag. Anything else can never be
         * decrypted and must count as lost, or the wallet could be neither repaired nor deleted.
         */
        internal fun wellFormed(blob: ByteArray): Boolean =
            blob.size == 3 + 12 + 64 + 16 && blob[0] == VERSION && blob[1].toInt() in 0..1 && blob[2].toInt() == 12

        /**
         * The slot a new key may take. Slot 0 is the fallback only when the file is known to be missing or damaged and so
         * protects nothing any more. Any other failure to read it is passed on: the key in the guessed slot could be the
         * one that still decrypts the seed, and it is deleted before the new one is made.
         */
        internal fun unusedSlot(currentSlot: () -> Int): Int =
            try { 1 - currentSlot() } catch (_: UnavailableException) { 0 }

        /** Overwrites a (ciphertext) file with zeros before deleting it. */
        fun wipeFile(f: File) {
            if (f.exists()) {
                f.writeBytes(ByteArray(f.length().toInt()))
                f.delete()
            }
        }

        fun forWallet(context: Context, id: String) = SeedStore(context, "seed-$id.enc", "coldsol-$id-key")
    }
}
