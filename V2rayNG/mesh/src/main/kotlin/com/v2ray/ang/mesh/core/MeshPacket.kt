package com.v2ray.ang.mesh.core

import java.nio.ByteBuffer
import java.security.MessageDigest

class MeshFormatException(message: String) : Exception(message)

/**
 * One message that floods across the Bluetooth mesh.
 *
 * Wire format (big-endian):
 *   [version 1][type 1][ttl 1][createdAt seconds 8][payload length 4][payload]
 *
 * The id is content-addressed: the first 8 bytes of SHA-256 over type, createdAt and payload.
 * The ttl is left out of the id, so the same message reaching a device over two paths is
 * recognised as one message.
 */
class MeshPacket(
    val type: Int,
    val ttl: Int,
    val createdAtSec: Long,
    val payload: ByteArray
) {
    init {
        require(type in 0..255) { "type out of range" }
        require(ttl in 0..255) { "ttl out of range" }
        require(payload.size <= MAX_PAYLOAD) { "payload too large" }
    }

    val id: Long by lazy { computeId(type, createdAtSec, payload) }

    fun withTtl(newTtl: Int): MeshPacket = MeshPacket(type, newTtl, createdAtSec, payload)

    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_SIZE + payload.size)
        buf.put(VERSION.toByte())
        buf.put(type.toByte())
        buf.put(ttl.toByte())
        buf.putLong(createdAtSec)
        buf.putInt(payload.size)
        buf.put(payload)
        return buf.array()
    }

    companion object {
        const val VERSION = 1
        const val HEADER_SIZE = 1 + 1 + 1 + 8 + 4
        const val MAX_PAYLOAD = 16 * 1024

        /** A [SignedBundle]. The only type relayed today; anything else is dropped. */
        const val TYPE_SIGNED_BUNDLE = 1

        const val DEFAULT_TTL = 7

        fun decode(bytes: ByteArray): MeshPacket {
            if (bytes.size < HEADER_SIZE) throw MeshFormatException("packet too short")
            val buf = ByteBuffer.wrap(bytes)
            val version = buf.get().toInt() and 0xff
            if (version != VERSION) throw MeshFormatException("unsupported version $version")
            val type = buf.get().toInt() and 0xff
            val ttl = buf.get().toInt() and 0xff
            val createdAt = buf.long
            val len = buf.int
            if (len < 0 || len > MAX_PAYLOAD) throw MeshFormatException("bad payload length")
            if (buf.remaining() != len) throw MeshFormatException("payload length mismatch")
            val payload = ByteArray(len)
            buf.get(payload)
            return MeshPacket(type, ttl, createdAt, payload)
        }

        fun computeId(type: Int, createdAtSec: Long, payload: ByteArray): Long {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(type.toByte())
            md.update(ByteBuffer.allocate(8).putLong(createdAtSec).array())
            md.update(payload)
            return ByteBuffer.wrap(md.digest(), 0, 8).long
        }
    }
}
