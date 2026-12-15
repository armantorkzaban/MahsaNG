package com.v2ray.ang.mesh.core

import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * The public keys the app trusts, pinned at build time. Only bundles signed by one of these are
 * accepted or relayed. More than one key allows rotation: ship the new key in a release, start
 * signing with it, and drop the old key in a later release.
 */
class TrustAnchors(publicKeysDer: List<ByteArray>) {
    private val keys: Map<Long, PublicKey> = publicKeysDer.associate { der ->
        keyIdOf(der) to KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der))
    }

    fun find(keyId: Long): PublicKey? = keys[keyId]

    val isEmpty: Boolean get() = keys.isEmpty()

    companion object {
        /** First 8 bytes of SHA-256 over the DER SubjectPublicKeyInfo. */
        fun keyIdOf(publicKeyDer: ByteArray): Long =
            ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(publicKeyDer), 0, 8).long
    }
}

/**
 * A config update signed by the server. Phones never sign; they only verify and relay.
 *
 * Wire format (big-endian):
 *   [format version 1][key id 8][createdAt 8][validUntil 8][content type 1]
 *   [content length 4][content][signature length 2][DER ECDSA P-256 / SHA-256 signature]
 *
 * The signature covers DOMAIN followed by every byte before the signature length.
 *
 * Content types:
 *   [CONTENT_LINKS]  share links (vless://, vmess://, ...), UTF-8, one per line
 *   [CONTENT_OPAQUE] bytes the mesh does not read, e.g. a client's own encrypted config format;
 *                    the app hands them to its own decoder
 */
class SignedBundle private constructor(
    val keyId: Long,
    val createdAtSec: Long,
    val validUntilSec: Long,
    val contentType: Int,
    val content: ByteArray,
    private val signedPart: ByteArray,
    private val signature: ByteArray
) {
    /** Share links, for [CONTENT_LINKS] bundles. */
    val links: List<String> by lazy {
        if (contentType != CONTENT_LINKS) emptyList()
        else String(content, Charsets.UTF_8).split("\n").map { it.trim() }.filter { it.isNotEmpty() }
    }

    enum class Verdict { OK, UNKNOWN_KEY, BAD_SIGNATURE, NOT_YET_VALID, EXPIRED, BAD_VALIDITY }

    fun verify(anchors: TrustAnchors, nowSec: Long): Verdict {
        val key = anchors.find(keyId) ?: return Verdict.UNKNOWN_KEY
        val ok = try {
            val sig = Signature.getInstance(SIG_ALG)
            sig.initVerify(key)
            sig.update(DOMAIN_BYTES)
            sig.update(signedPart)
            sig.verify(signature)
        } catch (e: Exception) {
            false
        }
        if (!ok) return Verdict.BAD_SIGNATURE
        if (validUntilSec <= createdAtSec || validUntilSec - createdAtSec > MAX_VALIDITY_SEC) return Verdict.BAD_VALIDITY
        if (createdAtSec > nowSec + MAX_FUTURE_SKEW_SEC) return Verdict.NOT_YET_VALID
        if (nowSec > validUntilSec) return Verdict.EXPIRED
        return Verdict.OK
    }

    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(signedPart.size + 2 + signature.size)
        buf.put(signedPart)
        buf.putShort(signature.size.toShort())
        buf.put(signature)
        return buf.array()
    }

    fun toPacket(ttl: Int = MeshPacket.DEFAULT_TTL): MeshPacket =
        MeshPacket(MeshPacket.TYPE_SIGNED_BUNDLE, ttl, createdAtSec, encode())

    companion object {
        const val FORMAT_VERSION = 1
        const val CONTENT_LINKS = 1
        const val CONTENT_OPAQUE = 2

        /** A bundle may claim at most this long a life; short validity limits replay. */
        const val MAX_VALIDITY_SEC = 30L * 24 * 3600
        const val MAX_FUTURE_SKEW_SEC = 10L * 60

        const val DOMAIN = "mahsang-mesh-signed-bundle-v1"
        private val DOMAIN_BYTES = DOMAIN.toByteArray(Charsets.US_ASCII)
        private const val SIG_ALG = "SHA256withECDSA"
        private const val HEADER = 1 + 8 + 8 + 8 + 1 + 4

        fun decode(bytes: ByteArray): SignedBundle {
            try {
                val buf = ByteBuffer.wrap(bytes)
                val version = buf.get().toInt() and 0xff
                if (version != FORMAT_VERSION) throw MeshFormatException("unsupported bundle version")
                val keyId = buf.long
                val createdAt = buf.long
                val validUntil = buf.long
                val type = buf.get().toInt() and 0xff
                if (type != CONTENT_LINKS && type != CONTENT_OPAQUE) throw MeshFormatException("unknown content type")
                val len = buf.int
                if (len < 0 || len > MeshPacket.MAX_PAYLOAD) throw MeshFormatException("bad content length")
                val content = ByteArray(len).also { buf.get(it) }
                val signedPart = bytes.copyOfRange(0, HEADER + len)
                val sigLen = buf.short.toInt() and 0xffff
                val sig = ByteArray(sigLen).also { buf.get(it) }
                if (buf.hasRemaining()) throw MeshFormatException("trailing bytes")
                return SignedBundle(keyId, createdAt, validUntil, type, content, signedPart, sig)
            } catch (e: MeshFormatException) {
                throw e
            } catch (e: Exception) {
                throw MeshFormatException("malformed bundle")
            }
        }

        /**
         * Decodes and checks a packet from the mesh. Returns null for anything that is not a
         * current bundle signed by a pinned key; such packets must not be relayed either.
         */
        fun fromPacket(packet: MeshPacket, anchors: TrustAnchors, nowSec: Long): SignedBundle? {
            if (packet.type != MeshPacket.TYPE_SIGNED_BUNDLE) return null
            val b = try {
                decode(packet.payload)
            } catch (e: MeshFormatException) {
                return null
            }
            // The packet date drives the flood's expiry; it must equal the signed date.
            if (b.createdAtSec != packet.createdAtSec) return null
            return if (b.verify(anchors, nowSec) == Verdict.OK) b else null
        }

        /** Builds the bytes that get signed. Used by tests; the server tool does the same. */
        fun signedPart(keyId: Long, createdAt: Long, validUntil: Long, type: Int, content: ByteArray): ByteArray {
            val buf = ByteBuffer.allocate(HEADER + content.size)
            buf.put(FORMAT_VERSION.toByte())
            buf.putLong(keyId)
            buf.putLong(createdAt)
            buf.putLong(validUntil)
            buf.put(type.toByte())
            buf.putInt(content.size)
            buf.put(content)
            return buf.array()
        }

        fun assemble(signedPart: ByteArray, signature: ByteArray): ByteArray {
            val buf = ByteBuffer.allocate(signedPart.size + 2 + signature.size)
            buf.put(signedPart)
            buf.putShort(signature.size.toShort())
            buf.put(signature)
            return buf.array()
        }
    }
}
