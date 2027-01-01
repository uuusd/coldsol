package org.coldsol.signer

import com.sparrowwallet.hummingbird.UR
import com.sparrowwallet.hummingbird.URDecoder
import com.sparrowwallet.hummingbird.UREncoder
import co.nstant.`in`.cbor.CborDecoder
import co.nstant.`in`.cbor.model.Array as CborArray
import co.nstant.`in`.cbor.model.ByteString
import co.nstant.`in`.cbor.model.Map as CborMap
import co.nstant.`in`.cbor.model.UnicodeString
import co.nstant.`in`.cbor.model.UnsignedInteger
import org.coldsol.signer.crypto.Base58
import org.coldsol.signer.crypto.Bip39
import org.coldsol.signer.crypto.Ed25519
import org.coldsol.signer.crypto.Fingerprint
import org.coldsol.signer.crypto.hexToBytes
import org.coldsol.signer.solana.Programs
import org.coldsol.signer.solana.Risk
import org.coldsol.signer.ur.KeystoneUr
import org.coldsol.signer.vault.AccountDeriver
import org.coldsol.signer.vault.PathScheme
import org.coldsol.signer.vault.RejectedException
import org.coldsol.signer.vault.Review
import org.coldsol.signer.vault.SignLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SignFlowTest {
    private val seed = Bip39.toSeed(ABANDON, "")
    private val fp = Fingerprint.master(seed)
    private val accounts = AccountDeriver.derive(seed, PathScheme.BIP44_CHANGE)
    private val me = accounts[0]
    private val recipient = Base58.decode("Hh8QwFUA6MtVu1qAoq12ucvFHNwCcVTV7hpWjeY1Hztb")
    private val requestId = "9b1deb4d3b7d4bad9bdd2b0d7b3dcb6d".hexToBytes()

    /** Builds the exact CBOR @keystonehq/bc-ur-registry-sol produces for a sign request. */
    private fun request(data: ByteArray, signType: Int, path: List<Int> = listOf(44, 501, 0, 0), xfp: ByteArray = fp): ByteArray {
        val comps = CborArray()
        path.forEach { comps.add(UnsignedInteger(it.toLong())); comps.add(co.nstant.`in`.cbor.model.SimpleValue.TRUE) }
        val keypath = CborMap().put(UnsignedInteger(1), comps)
            .put(UnsignedInteger(2), UnsignedInteger(java.math.BigInteger(1, xfp).toLong()))
        keypath.setTag(304)
        val id = ByteString(requestId); id.setTag(37)
        val map = CborMap()
            .put(UnsignedInteger(1), id)
            .put(UnsignedInteger(5), UnicodeString("Solflare"))
            .put(UnsignedInteger(2), ByteString(data))
            .put(UnsignedInteger(6), UnsignedInteger(signType.toLong()))
            .put(UnsignedInteger(3), keypath)
        val out = java.io.ByteArrayOutputStream()
        co.nstant.`in`.cbor.CborEncoder(out).encode(map)
        return out.toByteArray()
    }

    private fun solTransfer(lamports: Long, from: ByteArray = me.publicKey) =
        TestTx(signers = listOf(from), writableUnsigned = listOf(recipient), readonlyUnsigned = listOf(Base58.decode(Programs.SYSTEM)))
            .ix(Programs.SYSTEM, listOf(from, recipient), TestTx.u32(2) + TestTx.u64(lamports))
            .build()

    @Test fun solTransferEndToEndThroughAnimatedUr() {
        val msg = solTransfer(1_500_000_000)
        // Simulate Solflare -> animated QR -> scanner
        val encoder = UREncoder(UR(KeystoneUr.TYPE_SOL_SIGN_REQUEST, request(msg, 1)), 40, 10, 0)
        val decoder = URDecoder()
        while (decoder.result == null) decoder.receivePart(encoder.nextPart().uppercase())
        val req = KeystoneUr.decodeSignRequest(decoder.result.ur.cborBytes)
        assertEquals("Solflare", req.origin)

        val review = SignLogic.review(req, fp, accounts) as Review.Transaction
        val ix = review.summary.instructions.single()
        assertEquals("Transfer SOL", ix.title)
        assertEquals("1.5 SOL", ix.fields.first { it.label == "Amount" }.value)
        assertEquals("Hh8QwFUA6MtVu1qAoq12ucvFHNwCcVTV7hpWjeY1Hztb (this wallet Account 2)", ix.fields.first { it.label == "To" }.value)
        assertEquals(Risk.INFO, review.summary.worstRisk)
        assertEquals(5000L, review.summary.estimatedMaxFeeLamports.toLong())
        assertEquals("1.5 SOL", review.summary.headlines.single().amount)

        val sig = SignLogic.sign(seed, review.account, req.signData)
        assertTrue(Ed25519.verify(me.publicKey, msg, sig))

        // Response must decode the way Solflare's SolSignature.fromCBOR does.
        val resp = CborDecoder.decode(KeystoneUr.encodeSignature(req.requestId, sig))[0] as CborMap
        val id = resp.get(UnsignedInteger(1)) as ByteString
        assertEquals(37L, id.tag.value)
        assertTrue(id.bytes.contentEquals(requestId))
        assertTrue((resp.get(UnsignedInteger(2)) as ByteString).bytes.contentEquals(sig))
    }

    @Test fun tokenTransferCheckedAndPriorityFee() {
        val usdc = Base58.decode("EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v")
        val src = ByteArray(32) { 1 }; val dst = ByteArray(32) { 2 }
        val cb = Base58.decode(Programs.COMPUTE_BUDGET); val tok = Base58.decode(Programs.TOKEN)
        val msg = TestTx(listOf(me.publicKey), writableUnsigned = listOf(src, dst), readonlyUnsigned = listOf(usdc, cb, tok), v0 = true)
            .ix(Programs.COMPUTE_BUDGET, emptyList(), byteArrayOf(2) + TestTx.u32(50_000))
            .ix(Programs.COMPUTE_BUDGET, emptyList(), byteArrayOf(3) + TestTx.u64(100_000))
            .ix(Programs.TOKEN, listOf(src, usdc, dst, me.publicKey), byteArrayOf(12) + TestTx.u64(12_340_000) + byteArrayOf(6))
            .build()
        val review = SignLogic.review(KeystoneUr.decodeSignRequest(request(msg, 1)), fp, accounts) as Review.Transaction
        assertEquals("v0", review.summary.version)
        val t = review.summary.instructions[2]
        assertEquals("12.34 USDC", t.fields.first { it.label == "Amount" }.value)
        assertEquals(5000L + 5000L, review.summary.estimatedMaxFeeLamports.toLong())
    }

    @Test fun unknownProgramIsDanger() {
        val prog = ByteArray(32) { 9 }
        val msg = TestTx(listOf(me.publicKey), readonlyUnsigned = listOf(prog)).ix(Base58.encode(prog), listOf(me.publicKey), byteArrayOf(1, 2, 3)).build()
        val review = SignLogic.review(KeystoneUr.decodeSignRequest(request(msg, 1)), fp, accounts) as Review.Transaction
        assertEquals(Risk.DANGER, review.summary.worstRisk)
    }

    @Test fun rejections() {
        fun rejected(block: () -> Unit) = try { block(); fail("expected rejection") } catch (_: RejectedException) {}
        // wrong master fingerprint
        rejected { SignLogic.review(KeystoneUr.decodeSignRequest(request(solTransfer(1), 1, xfp = byteArrayOf(1, 2, 3, 4))), fp, accounts) }
        // path not synced
        rejected { SignLogic.review(KeystoneUr.decodeSignRequest(request(solTransfer(1), 1, path = listOf(44, 501, 50, 0))), fp, accounts) }
        // we are not a signer
        rejected { SignLogic.review(KeystoneUr.decodeSignRequest(request(solTransfer(1, from = recipient), 1)), fp, accounts) }
        // garbage claiming to be a transaction must never be blind-signed
        rejected { SignLogic.review(KeystoneUr.decodeSignRequest(request(byteArrayOf(1, 2, 3), 1)), fp, accounts) }
        // trailing bytes after a valid message
        rejected { SignLogic.review(KeystoneUr.decodeSignRequest(request(solTransfer(1) + byteArrayOf(0), 1)), fp, accounts) }
    }

    @Test fun messageSigningShowsText() {
        val review = SignLogic.review(KeystoneUr.decodeSignRequest(request("Sign in to example.com".toByteArray(), 2)), fp, accounts)
        assertEquals("Sign in to example.com", (review as Review.OffchainMessage).text)
        // A transaction smuggled in as a "message" is still shown as a transaction.
        assertTrue(SignLogic.review(KeystoneUr.decodeSignRequest(request(solTransfer(5), 2)), fp, accounts) is Review.Transaction)
    }

    @Test fun multiAccountsMatchesKeystoneLayout() {
        val cbor = KeystoneUr.encodeMultiAccounts(fp, accounts.map { it.path to it.publicKey })
        val ur = UR(KeystoneUr.TYPE_MULTI_ACCOUNTS, cbor)
        val decoder = URDecoder()
        val enc = UREncoder(ur, 200, 10, 0)
        while (decoder.result == null) decoder.receivePart(enc.nextPart())
        val root = CborDecoder.decode(decoder.result.ur.cborBytes)[0] as CborMap
        assertEquals(0x73c5da0aL, (root.get(UnsignedInteger(1)) as UnsignedInteger).value.toLong())
        assertEquals("keystone 3", (root.get(UnsignedInteger(3)) as UnicodeString).string)
        val keys = (root.get(UnsignedInteger(2)) as CborArray).dataItems
        assertEquals(10, keys.size)
        val k0 = keys[0] as CborMap
        assertEquals(303L, k0.tag.value)
        assertTrue((k0.get(UnsignedInteger(3)) as ByteString).bytes.contentEquals(me.publicKey))
        assertEquals("SOL-0", (k0.get(UnsignedInteger(9)) as UnicodeString).string)
        val origin = k0.get(UnsignedInteger(6)) as CborMap
        assertEquals(304L, origin.tag.value)
        assertEquals(4L, (origin.get(UnsignedInteger(3)) as UnsignedInteger).value.toLong())
    }
}
