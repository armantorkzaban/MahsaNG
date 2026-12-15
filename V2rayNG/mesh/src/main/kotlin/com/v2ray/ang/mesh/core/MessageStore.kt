package com.v2ray.ang.mesh.core

/**
 * In-memory store for the gossip flood. Nothing is written to disk.
 *
 * - Every message id seen is remembered (bounded), so a message is delivered once.
 * - A message received from the network is kept for forwarding with its ttl reduced by one;
 *   at ttl 0 it is delivered locally but not passed on.
 * - Messages older than [maxAgeSec], or dated more than [maxFutureSkewSec] ahead, are refused.
 * - Peers exchange inventories (recently seen ids); each side pushes what the other lacks.
 */
class MessageStore(
    private val maxMessages: Int = 200,
    private val maxSeen: Int = 4096,
    private val maxAgeSec: Long = 24 * 3600,
    private val maxFutureSkewSec: Long = 10 * 60,
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 }
) {
    enum class Result { NEW, DUPLICATE, EXPIRED }

    // Insertion-ordered, so the eldest entry is first.
    private val forwardable = LinkedHashMap<Long, MeshPacket>()
    private val seen = LinkedHashMap<Long, Unit>()

    /**
     * Offer a packet. [fromNetwork] is false for messages this device creates; those keep their
     * full ttl. Returns NEW when the packet should be delivered to the app.
     */
    @Synchronized
    fun offer(packet: MeshPacket, fromNetwork: Boolean): Result {
        val now = clock()
        if (packet.createdAtSec < now - maxAgeSec || packet.createdAtSec > now + maxFutureSkewSec) {
            return Result.EXPIRED
        }
        val id = packet.id
        if (seen.containsKey(id)) return Result.DUPLICATE
        markSeen(id)
        val stored = if (fromNetwork) packet.withTtl(maxOf(0, packet.ttl - 1)) else packet
        if (stored.ttl > 0) {
            forwardable[id] = stored
            while (forwardable.size > maxMessages) {
                forwardable.remove(forwardable.keys.first())
            }
        }
        return Result.NEW
    }

    @Synchronized
    fun hasSeen(id: Long): Boolean = seen.containsKey(id)

    /**
     * Records a packet that failed verification: it is remembered as seen, so it is not checked
     * again, and it is never stored or relayed.
     */
    @Synchronized
    fun reject(packet: MeshPacket) {
        markSeen(packet.id)
    }

    /** Stops relaying stored packets that no longer pass [keep], e.g. superseded or expired bundles. */
    @Synchronized
    fun retain(keep: (MeshPacket) -> Boolean) {
        val it = forwardable.values.iterator()
        while (it.hasNext()) {
            if (!keep(it.next())) it.remove()
        }
    }

    /** Ids of the most recently seen messages, newest first. Sent to peers as our inventory. */
    @Synchronized
    fun inventory(max: Int): LongArray {
        val ids = seen.keys.toList()
        val n = minOf(max, ids.size)
        return LongArray(n) { ids[ids.size - 1 - it] }
    }

    /** Forwardable messages the peer does not list in its inventory, oldest first. */
    @Synchronized
    fun missingFor(peerInventory: Set<Long>): List<MeshPacket> {
        pruneExpired()
        return forwardable.values.filter { it.id !in peerInventory }
    }

    @Synchronized
    fun forwardableCount(): Int {
        pruneExpired()
        return forwardable.size
    }

    @Synchronized
    fun clear() {
        forwardable.clear()
        seen.clear()
    }

    private fun markSeen(id: Long) {
        seen[id] = Unit
        while (seen.size > maxSeen) {
            seen.remove(seen.keys.first())
        }
    }

    private fun pruneExpired() {
        val cutoff = clock() - maxAgeSec
        val it = forwardable.values.iterator()
        while (it.hasNext()) {
            if (it.next().createdAtSec < cutoff) it.remove()
        }
    }
}
