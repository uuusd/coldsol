package org.coldsol.signer.ur

import co.nstant.`in`.cbor.CborDecoder
import co.nstant.`in`.cbor.CborEncoder
import co.nstant.`in`.cbor.model.Array as CborArray
import co.nstant.`in`.cbor.model.ByteString
import co.nstant.`in`.cbor.model.DataItem
import co.nstant.`in`.cbor.model.Map as CborMap
import co.nstant.`in`.cbor.model.SimpleValue
import co.nstant.`in`.cbor.model.SimpleValueType
import co.nstant.`in`.cbor.model.UnicodeString
import co.nstant.`in`.cbor.model.UnsignedInteger
import org.coldsol.signer.crypto.DerivationPath
import java.io.ByteArrayOutputStream

/**
 * CBOR payloads of the Keystone QR protocol, byte-compatible with
 * @keystonehq/bc-ur-registry(-sol) and the Keystone 3 firmware.
 */
object KeystoneUr {
    const val TYPE_MULTI_ACCOUNTS = "crypto-multi-accounts"
    const val TYPE_SOL_SIGN_REQUEST = "sol-sign-request"
    const val TYPE_SOL_SIGNATURE = "sol-signature"

    private const val TAG_UUID = 37L
    private const val TAG_HDKEY = 303L
    private const val TAG_KEYPATH = 304L

    /** Name the Keystone 3 firmware puts in the `device` field when syncing with Solflare. */
    const val DEVICE_NAME = "keystone 3"

    const val SIGN_TYPE_TRANSACTION = 1
    const val SIGN_TYPE_MESSAGE = 2

    class SignRequest(
        val requestId: ByteArray?,
        val signData: ByteArray,
        val path: DerivationPath,
        val sourceFingerprint: ByteArray?,
        val address: ByteArray?,
        val origin: String?,
        val signType: Int,
    )

    fun encodeMultiAccounts(masterFingerprint: ByteArray, keys: List<Pair<DerivationPath, ByteArray>>, prefix: String = "SOL"): ByteArray {
        val hdKeys = CborArray()
        keys.forEachIndexed { i, (path, pubkey) ->
            val hdKey = CborMap()
                .put(uint(2), cborFalse())
                .put(uint(3), ByteString(pubkey))
                .put(uint(6), keypath(path, masterFingerprint).also { it.setTag(TAG_KEYPATH) })
                .put(uint(9), UnicodeString("$prefix-$i"))
            hdKey.setTag(TAG_HDKEY)
            hdKeys.add(hdKey)
        }
        val root = CborMap()
            .put(uint(1), UnsignedInteger(u32(masterFingerprint)))
            .put(uint(2), hdKeys)
            .put(uint(3), UnicodeString(DEVICE_NAME))
        return encode(root)
    }

    fun decodeSignRequest(cbor: ByteArray): SignRequest {
        CborGuard.check(cbor)
        val map = CborDecoder.decode(cbor).singleOrNull() as? CborMap ?: throw IllegalArgumentException("sign request is not a CBOR map")
        val requestId = (map.get(uint(1)) as? ByteString)?.bytes
        val signData = (map.get(uint(2)) as? ByteString)?.bytes ?: throw IllegalArgumentException("missing sign-data")
        val keypath = map.get(uint(3)) as? CborMap ?: throw IllegalArgumentException("missing derivation-path")
        val address = (map.get(uint(4)) as? ByteString)?.bytes
        val origin = (map.get(uint(5)) as? UnicodeString)?.string
        val signType = (map.get(uint(6)) as? UnsignedInteger)?.value?.let(::smallInt) ?: throw IllegalArgumentException("missing sign-type")

        val comps = (keypath.get(uint(1)) as? CborArray)?.dataItems ?: throw IllegalArgumentException("missing path components")
        require(comps.size % 2 == 0) { "malformed path components" }
        val indexes = comps.chunked(2).map { (idx, hardened) ->
            require((hardened as? SimpleValue)?.takeIf { it.tag == null }?.simpleValueType == SimpleValueType.TRUE) { "ed25519 supports only hardened paths" }
            (idx as? UnsignedInteger)?.value?.let(::smallInt) ?: throw IllegalArgumentException("wildcard path not allowed")
        }
        val fp = (keypath.get(uint(2)) as? UnsignedInteger)?.value?.let { v ->
            require(v.bitLength() <= 32) { "The master fingerprint exceeds 32 bits: $v" }
            v.toLong()
        }?.let { v ->
            byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
        }
        return SignRequest(requestId, signData, DerivationPath(indexes), fp, address, origin, signType)
    }

    fun encodeSignature(requestId: ByteArray?, signature: ByteArray): ByteArray {
        val map = CborMap()
        if (requestId != null) map.put(uint(1), ByteString(requestId).also { it.setTag(TAG_UUID) })
        map.put(uint(2), ByteString(signature))
        return encode(map)
    }

    private fun keypath(path: DerivationPath, fingerprint: ByteArray): CborMap {
        val comps = CborArray()
        path.components.forEach { comps.add(UnsignedInteger(it.toLong())); comps.add(cborTrue()) }
        return CborMap()
            .put(uint(1), comps)
            .put(uint(2), UnsignedInteger(u32(fingerprint)))
            .put(uint(3), UnsignedInteger(path.components.size.toLong()))
    }

    /** Rejects values that BigInteger.toInt() would silently truncate (e.g. 2^32 + 44 becoming 44). */
    private fun smallInt(v: java.math.BigInteger): Int {
        require(v.signum() >= 0 && v.bitLength() <= 31) { "Value out of range: $v" }
        return v.toInt()
    }

    private fun uint(v: Int) = UnsignedInteger(v.toLong())

    // Fresh instances: the library's SimpleValue.TRUE/FALSE are shared, mutable (tag) singletons.
    private fun cborTrue() = SimpleValue(SimpleValueType.TRUE)
    private fun cborFalse() = SimpleValue(SimpleValueType.FALSE)

    private fun u32(b: ByteArray): Long =
        ((b[0].toLong() and 0xff) shl 24) or ((b[1].toLong() and 0xff) shl 16) or ((b[2].toLong() and 0xff) shl 8) or (b[3].toLong() and 0xff)

    private fun encode(item: DataItem): ByteArray =
        ByteArrayOutputStream().also { CborEncoder(it).encode(item) }.toByteArray()
}
