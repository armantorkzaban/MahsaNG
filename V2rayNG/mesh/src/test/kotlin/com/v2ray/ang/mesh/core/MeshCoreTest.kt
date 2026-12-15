package com.v2ray.ang.mesh.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshPacketTest {
    @Test
    fun roundTrip() {
        val p = MeshPacket(1, 5, 1_700_000_000L, "hello".toByteArray())
        val d = MeshPacket.decode(p.encode())
        assertEquals(1, d.type)
        assertEquals(5, d.ttl)
        assertEquals(1_700_000_000L, d.createdAtSec)
        assertArrayEquals("hello".toByteArray(), d.payload)
        assertEquals(p.id, d.id)
    }

    @Test
    fun idIgnoresTtl() {
        val p = MeshPacket(1, 7, 100L, byteArrayOf(1, 2, 3))
        assertEquals(p.id, p.withTtl(1).id)
        assertNotEquals(p.id, MeshPacket(1, 7, 101L, byteArrayOf(1, 2, 3)).id)
    }

    @Test(expected = MeshFormatException::class)
    fun rejectsTruncated() {
        val enc = MeshPacket(1, 5, 1L, ByteArray(10)).encode()
        MeshPacket.decode(enc.copyOf(enc.size - 1))
    }

    @Test(expected = MeshFormatException::class)
    fun rejectsWrongVersion() {
        val enc = MeshPacket(1, 5, 1L, ByteArray(1)).encode()
        enc[0] = 9
        MeshPacket.decode(enc)
    }

    @Test(expected = MeshFormatException::class)
    fun rejectsOversizedLength() {
        val enc = MeshPacket(1, 5, 1L, ByteArray(1)).encode()
        // overwrite length field with a huge value
        enc[11] = 0x7f
        MeshPacket.decode(enc)
    }
}

class MessageStoreTest {
    private var now = 1_000_000L
    private fun store() = MessageStore(maxMessages = 3, maxSeen = 5, clock = { now })
    private fun pkt(n: Int, ttl: Int = 3, at: Long = now) = MeshPacket(1, ttl, at, byteArrayOf(n.toByte()))

    @Test
    fun deliversOnceAndDecrementsTtl() {
        val s = store()
        assertEquals(MessageStore.Result.NEW, s.offer(pkt(1, ttl = 3), fromNetwork = true))
        assertEquals(MessageStore.Result.DUPLICATE, s.offer(pkt(1, ttl = 3), fromNetwork = true))
        val fwd = s.missingFor(emptySet())
        assertEquals(1, fwd.size)
        assertEquals(2, fwd[0].ttl)
    }

    @Test
    fun ownMessagesKeepFullTtl() {
        val s = store()
        s.offer(pkt(1, ttl = 7), fromNetwork = false)
        assertEquals(7, s.missingFor(emptySet())[0].ttl)
    }

    @Test
    fun lastHopIsDeliveredButNotForwarded() {
        val s = store()
        assertEquals(MessageStore.Result.NEW, s.offer(pkt(1, ttl = 1), fromNetwork = true))
        assertEquals(MessageStore.Result.NEW, s.offer(pkt(2, ttl = 0), fromNetwork = true))
        assertEquals(0, s.forwardableCount())
        // still remembered as seen
        assertEquals(MessageStore.Result.DUPLICATE, s.offer(pkt(2, ttl = 0), fromNetwork = true))
    }

    @Test
    fun refusesOldAndFutureMessages() {
        val s = store()
        assertEquals(MessageStore.Result.EXPIRED, s.offer(pkt(1, at = now - 25 * 3600), true))
        assertEquals(MessageStore.Result.EXPIRED, s.offer(pkt(2, at = now + 3600), true))
        assertEquals(MessageStore.Result.NEW, s.offer(pkt(3, at = now + 60), true))
    }

    @Test
    fun boundsAndInventory() {
        val s = store()
        (1..4).forEach { s.offer(pkt(it), true) }
        assertEquals(3, s.forwardableCount())
        val inv = s.inventory(10)
        assertEquals(4, inv.size)
        assertEquals(pkt(4).id, inv[0]) // newest first
        // peer that already has 3 and 4 only needs 2
        val missing = s.missingFor(setOf(pkt(3).id, pkt(4).id))
        assertEquals(listOf(pkt(2).id), missing.map { it.id })
    }

    @Test
    fun rejectedPacketsAreRememberedButNeverRelayed() {
        val s = store()
        s.reject(pkt(1))
        assertTrue(s.hasSeen(pkt(1).id))
        assertEquals(0, s.forwardableCount())
        assertEquals(MessageStore.Result.DUPLICATE, s.offer(pkt(1), true))
        assertEquals(0, s.forwardableCount())
    }

    @Test
    fun retainDropsSupersededPackets() {
        val s = store()
        s.offer(pkt(1, at = now - 100), true)
        s.offer(pkt(2, at = now), true)
        s.retain { it.createdAtSec >= now }
        assertEquals(listOf(pkt(2).id), s.missingFor(emptySet()).map { it.id })
    }

    @Test
    fun expiresStoredMessages() {
        val s = store()
        s.offer(pkt(1), true)
        now += 25 * 3600
        assertEquals(0, s.forwardableCount())
    }
}

class FragmenterTest {
    @Test
    fun splitAndReassemble() {
        val data = ByteArray(1000) { it.toByte() }
        val frames = Fragmenter.split(data, 100)
        assertEquals(11, frames.size) // 93 bytes per frame
        val r = Reassembler()
        var out: ByteArray? = null
        frames.reversed().forEach { out = r.accept("peer", it) ?: out }
        assertArrayEquals(data, out)
    }

    @Test
    fun interleavedSendersStaySeparate() {
        val a = ByteArray(300) { 1 }
        val b = ByteArray(300) { 2 }
        val fa = Fragmenter.split(a, 64)
        val fb = Fragmenter.split(b, 64)
        val r = Reassembler()
        val got = mutableListOf<ByteArray>()
        for (i in fa.indices) {
            r.accept("A", fa[i])?.let { got.add(it) }
            r.accept("B", fb[i])?.let { got.add(it) }
        }
        assertEquals(2, got.size)
        assertArrayEquals(a, got[0])
        assertArrayEquals(b, got[1])
    }

    @Test
    fun duplicateFramesAreIgnored() {
        val data = ByteArray(200) { 7 }
        val frames = Fragmenter.split(data, 64)
        val r = Reassembler()
        assertNull(r.accept("p", frames[0]))
        assertNull(r.accept("p", frames[0]))
        var out: ByteArray? = null
        frames.drop(1).forEach { out = r.accept("p", it) ?: out }
        assertArrayEquals(data, out)
    }

    @Test
    fun oversizedTransferIsDropped() {
        val r = Reassembler(maxBytes = 100)
        val frames = Fragmenter.split(ByteArray(500), 64)
        frames.forEach { assertNull(r.accept("p", it)) }
    }

    @Test
    fun staleTransferTimesOut() {
        var t = 0L
        val r = Reassembler(timeoutMs = 1000, clock = { t })
        val frames = Fragmenter.split(ByteArray(200), 64)
        r.accept("p", frames[0])
        t = 5000
        // remaining frames alone cannot complete the timed-out transfer
        frames.drop(1).forEach { assertNull(r.accept("p", it)) }
    }

    @Test
    fun garbageIsIgnored() {
        assertNull(Reassembler().accept("p", byteArrayOf(1, 2, 3)))
        assertNull(Fragmenter.parse(ByteArray(10)))
    }
}

class ShareDescriptorTest {
    @Test
    fun txtRoundTrip() {
        val d = ShareDescriptor(10848, 10849, "Sara's phone")
        assertEquals(d, ShareDescriptor.fromTxt(d.toTxt()))
    }

    @Test
    fun rejectsBadTxt() {
        assertNull(ShareDescriptor.fromTxt(mapOf("v" to "2", "s" to "1", "h" to "2")))
        assertNull(ShareDescriptor.fromTxt(mapOf("v" to "1", "s" to "0", "h" to "2")))
        assertNull(ShareDescriptor.fromTxt(mapOf("v" to "1", "s" to "x", "h" to "2")))
    }

    @Test
    fun labelIsCleanedAndCapped() {
        val d = ShareDescriptor.fromTxt(mapOf("v" to "1", "s" to "1", "h" to "2", "n" to "a\u0000b" + "x".repeat(50)))!!
        assertEquals(ShareDescriptor.MAX_LABEL, d.label.length)
        assertFalse(d.label.contains('\u0000'))
    }

    @Test
    fun wifiQrEscapes() {
        assertEquals("WIFI:T:WPA;S:DIRECT-ab;P:p\\;w\\:d;;", ShareDescriptor.wifiQrPayload("DIRECT-ab", "p;w:d"))
    }
}
