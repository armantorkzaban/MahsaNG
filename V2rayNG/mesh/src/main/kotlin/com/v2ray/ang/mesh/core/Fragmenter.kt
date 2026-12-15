package com.v2ray.ang.mesh.core

import java.nio.ByteBuffer
import java.security.SecureRandom

/**
 * Splits an encoded packet into GATT-sized frames and puts them back together.
 *
 * Frame: [magic 1][transfer key 4][index 1][count 1][data]
 */
object Fragmenter {
    const val MAGIC: Byte = 0x4D
    const val HEADER_SIZE = 1 + 4 + 1 + 1
    const val MAX_FRAMES = 255

    private val random = SecureRandom()

    /** [maxFrameSize] is the usable ATT payload, i.e. MTU - 3. */
    fun split(data: ByteArray, maxFrameSize: Int): List<ByteArray> {
        val chunk = maxFrameSize - HEADER_SIZE
        require(chunk > 0) { "frame size too small" }
        val count = maxOf(1, (data.size + chunk - 1) / chunk)
        require(count <= MAX_FRAMES) { "message too large for frame size" }
        val key = random.nextInt()
        return (0 until count).map { i ->
            val from = i * chunk
            val to = minOf(data.size, from + chunk)
            val buf = ByteBuffer.allocate(HEADER_SIZE + (to - from))
            buf.put(MAGIC)
            buf.putInt(key)
            buf.put(i.toByte())
            buf.put(count.toByte())
            buf.put(data, from, to - from)
            buf.array()
        }
    }

    data class Frame(val key: Int, val index: Int, val count: Int, val data: ByteArray)

    fun parse(frame: ByteArray): Frame? {
        if (frame.size < HEADER_SIZE || frame[0] != MAGIC) return null
        val buf = ByteBuffer.wrap(frame)
        buf.get()
        val key = buf.int
        val index = buf.get().toInt() and 0xff
        val count = buf.get().toInt() and 0xff
        if (count == 0 || index >= count) return null
        val data = ByteArray(buf.remaining())
        buf.get(data)
        return Frame(key, index, count, data)
    }
}

/**
 * Collects frames per sender until a message is complete. Partial transfers are dropped after
 * [timeoutMs], and a single transfer may not exceed [maxBytes].
 */
class Reassembler(
    private val maxBytes: Int = MeshPacket.HEADER_SIZE + MeshPacket.MAX_PAYLOAD,
    private val timeoutMs: Long = 30_000,
    private val maxPending: Int = 32,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private class Pending(val count: Int, val startedAt: Long) {
        val parts = arrayOfNulls<ByteArray>(count)
        var received = 0
        var bytes = 0
    }

    private val pending = LinkedHashMap<String, Pending>()

    /** Returns the whole message once its last frame arrives, otherwise null. */
    @Synchronized
    fun accept(sender: String, raw: ByteArray): ByteArray? {
        val frame = Fragmenter.parse(raw) ?: return null
        val now = clock()
        pending.entries.removeAll { now - it.value.startedAt > timeoutMs }

        val key = sender + "/" + frame.key
        var p = pending[key]
        if (p == null) {
            if (pending.size >= maxPending) pending.remove(pending.keys.first())
            p = Pending(frame.count, now)
            pending[key] = p
        }
        if (p.count != frame.count) {
            pending.remove(key)
            return null
        }
        if (p.parts[frame.index] == null) {
            p.bytes += frame.data.size
            if (p.bytes > maxBytes) {
                pending.remove(key)
                return null
            }
            p.parts[frame.index] = frame.data
            p.received++
        }
        if (p.received < p.count) return null

        pending.remove(key)
        val out = ByteBuffer.allocate(p.bytes)
        p.parts.forEach { out.put(it!!) }
        return out.array()
    }

    @Synchronized
    fun clear() = pending.clear()
}
