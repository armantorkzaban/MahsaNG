package com.v2ray.ang.mesh.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * The fixtures were made by tools/mesh_sign.py with a throwaway test key (created 1765000000,
 * valid 7 days). Verifying them here proves the server tool and the app agree on the format.
 */
class SignedBundleTest {
    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("fixtures/$name")!!.readBytes().toString(Charsets.UTF_8).trim()

    private fun b64(name: String) = Base64.getDecoder().decode(fixture(name))

    private val anchors = TrustAnchors(listOf(b64("test-pubkey.b64")))
    private val created = 1_765_000_000L
    private val during = created + 3600

    @Test
    fun toolSignedLinksVerify() {
        val b = SignedBundle.decode(b64("links.b64"))
        assertEquals(SignedBundle.Verdict.OK, b.verify(anchors, during))
        assertEquals(2, b.links.size)
        assertEquals(created, b.createdAtSec)
        assertEquals(created + 7 * 86400, b.validUntilSec)
    }

    @Test
    fun toolSignedOpaqueVerifiesAndIsUntouched() {
        val b = SignedBundle.decode(b64("opaque.b64"))
        assertEquals(SignedBundle.Verdict.OK, b.verify(anchors, during))
        assertEquals(SignedBundle.CONTENT_OPAQUE, b.contentType)
        val raw = javaClass.classLoader!!.getResourceAsStream("fixtures/opaque.bin")!!.readBytes()
        assertArrayEquals(raw, b.content)
        assertEquals(emptyList<String>(), b.links)
    }

    @Test
    fun otherKeyIsRefused() {
        assertEquals(SignedBundle.Verdict.UNKNOWN_KEY, SignedBundle.decode(b64("other-key.b64")).verify(anchors, during))
    }

    @Test
    fun noPinnedKeysMeansNothingIsAccepted() {
        val none = TrustAnchors(emptyList())
        assertEquals(SignedBundle.Verdict.UNKNOWN_KEY, SignedBundle.decode(b64("links.b64")).verify(none, during))
    }

    @Test
    fun expiryAndFutureDates() {
        val b = SignedBundle.decode(b64("links.b64"))
        assertEquals(SignedBundle.Verdict.EXPIRED, b.verify(anchors, created + 8 * 86400))
        assertEquals(SignedBundle.Verdict.NOT_YET_VALID, b.verify(anchors, created - 3600))
        assertEquals(SignedBundle.Verdict.OK, b.verify(anchors, created - 60)) // small clock skew is fine
    }

    @Test
    fun everyFlippedByteIsCaught() {
        val good = b64("links.b64")
        // Flip one byte at a time across header, content and signature.
        for (i in good.indices) {
            val bad = good.copyOf()
            bad[i] = (bad[i].toInt() xor 0x01).toByte()
            val verdict = try {
                SignedBundle.decode(bad).verify(anchors, during)
            } catch (e: MeshFormatException) {
                null
            }
            assertNotEquals("flipped byte $i still verified", SignedBundle.Verdict.OK, verdict)
        }
    }

    @Test
    fun packetPathAcceptsOnlyGoodBundles() {
        val b = SignedBundle.decode(b64("links.b64"))
        val p = MeshPacket.decode(b.toPacket().encode())
        assertNotNull(SignedBundle.fromPacket(p, anchors, during))
        // re-dated packet
        assertNull(SignedBundle.fromPacket(MeshPacket(p.type, p.ttl, p.createdAtSec + 1, p.payload), anchors, during))
        // wrong type
        assertNull(SignedBundle.fromPacket(MeshPacket(99, p.ttl, p.createdAtSec, p.payload), anchors, during))
        // unknown key
        val other = SignedBundle.decode(b64("other-key.b64")).toPacket()
        assertNull(SignedBundle.fromPacket(other, anchors, during))
        // garbage
        assertNull(SignedBundle.fromPacket(MeshPacket(1, 3, created, ByteArray(50) { 7 }), anchors, during))
    }

    @Test
    fun overlongValidityIsRefusedEvenIfSigned() {
        val gen = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val kp = gen.generateKeyPair()
        val der = kp.public.encoded
        val part = SignedBundle.signedPart(
            TrustAnchors.keyIdOf(der), created, created + 60L * 86400, SignedBundle.CONTENT_LINKS,
            "vless://x@example.com:443".toByteArray()
        )
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(kp.private)
            update(SignedBundle.DOMAIN.toByteArray())
            update(part)
        }.sign()
        val b = SignedBundle.decode(SignedBundle.assemble(part, sig))
        assertEquals(SignedBundle.Verdict.BAD_VALIDITY, b.verify(TrustAnchors(listOf(der)), during))
    }
}
