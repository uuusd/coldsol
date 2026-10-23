package org.coldsol.signer

import com.sparrowwallet.hummingbird.UR
import com.sparrowwallet.hummingbird.URDecoder
import com.sparrowwallet.hummingbird.UREncoder
import org.coldsol.signer.crypto.Bip39
import org.coldsol.signer.crypto.Fingerprint
import org.coldsol.signer.ur.KeystoneUr
import org.coldsol.signer.vault.AccountDeriver
import org.coldsol.signer.vault.PathScheme
import org.coldsol.signer.vault.Review
import org.coldsol.signer.vault.SignLogic
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Exchanges QR payloads with the official Keystone JS libraries (scripts in tools/interop).
 * Skipped unless COLDSOL_INTEROP_DIR is set.
 */
class InteropTest {
    private val dir = System.getenv("COLDSOL_INTEROP_DIR")?.let(::File)
    private val seed = Bip39.toSeed(ABANDON, "")
    private val accounts = AccountDeriver.derive(seed, PathScheme.BIP44_CHANGE)

    @Test fun writeSyncUr() {
        assumeTrue(dir != null)
        val ur = UR(KeystoneUr.TYPE_MULTI_ACCOUNTS, KeystoneUr.encodeMultiAccounts(Fingerprint.master(seed), accounts.map { it.path to it.publicKey }))
        val enc = UREncoder(ur, 200, 10, 0)
        File(dir, "sync.txt").writeText((0 until enc.seqLen * 3).joinToString("\n") { enc.nextPart().uppercase() })
    }

    @Test fun signJsRequest() {
        assumeTrue(dir != null && File(dir, "request.txt").exists())
        val decoder = URDecoder()
        File(dir, "request.txt").readLines().filter { it.isNotBlank() }.forEach { decoder.receivePart(it.lowercase()) }
        val ur = decoder.result.ur
        val req = KeystoneUr.decodeSignRequest(ur.cborBytes)
        val review = SignLogic.review(req, Fingerprint.master(seed), accounts)
        if (review is Review.Transaction) {
            File(dir, "review.txt").writeText(review.summary.instructions.joinToString("\n") { ix ->
                ix.title + " | " + ix.fields.joinToString(" | ") { "${it.label}=${it.value}" }
            })
        }
        val sig = SignLogic.sign(seed, review.account, req.signData)
        val out = UREncoder(UR(KeystoneUr.TYPE_SOL_SIGNATURE, KeystoneUr.encodeSignature(req.requestId, sig)), 200, 10, 0)
        File(dir, "signature.txt").writeText(out.nextPart().uppercase())
    }
}
