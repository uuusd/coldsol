package org.coldsol.signer.vault

/**
 * A seed decrypted ahead of time, so the slow part (typing a long device password) happens before Solflare
 * builds the transaction instead of while its recent blockhash is expiring. It exists only in memory, for one
 * wallet, and is wiped after one signature, on expiry, when locked by hand, or when the app leaves the screen.
 *
 * [clock] is a monotonic millisecond clock (SystemClock.elapsedRealtime on the device).
 */
class UnlockSession(val walletId: String, seed: ByteArray, private val clock: () -> Long, durationMillis: Long = DURATION_MILLIS) {
    private val expiresAt = clock() + durationMillis
    private var seed: ByteArray? = seed

    fun remainingMillis(): Long = if (seed == null) 0 else (expiresAt - clock()).coerceAtLeast(0)

    val isActive: Boolean get() = remainingMillis() > 0

    /** Runs [block] with the seed and wipes it: a session signs at most once. Null when expired or already used. */
    fun <T> consume(block: (ByteArray) -> T): T? {
        val s = seed ?: return null
        seed = null
        try {
            return if (clock() >= expiresAt) null else block(s)
        } finally {
            s.fill(0)
        }
    }

    fun wipe() {
        seed?.fill(0)
        seed = null
    }

    companion object {
        const val DURATION_MILLIS = 180_000L
    }
}
