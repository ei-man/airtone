package com.airtone.protocol

/**
 * The last N audio packets, for resends. A receiver only asks for packets still
 * in its buffer, so the ring need only be that deep. A power of two, so the
 * index is a mask. Allocated up front.
 *
 * The audio thread stores and the control thread fetches under one lock, which
 * is uncontended unless a packet was lost.
 */
class PacketRing(requestedCapacity: Int, private val maxPacketBytes: Int) {

    /** Slots, rounded up to a power of two. */
    val capacity: Int = Integer.highestOneBit(maxOf(1, requestedCapacity - 1)) * 2

    private val mask = capacity - 1
    private val slots = Array(capacity) { ByteArray(maxPacketBytes) }
    private val lengths = IntArray(capacity)

    /** Each slot's sequence, checked on fetch since slots are reused; [EMPTY] at first. */
    private val sequences = IntArray(capacity) { EMPTY }

    private val lock = Any()

    /** Copies one sent packet in, evicting whatever occupied the slot. */
    fun store(sequence: Int, packet: ByteArray, length: Int) {
        require(length <= maxPacketBytes) { "packet of $length exceeds ring slot $maxPacketBytes" }
        val index = sequence and mask
        synchronized(lock) {
            System.arraycopy(packet, 0, slots[index], 0, length)
            lengths[index] = length
            sequences[index] = sequence
        }
    }

    /**
     * Copies the packet with [sequence] into [into] at [offset], returning its
     * length, or -1 when it has already been overwritten.
     */
    fun fetch(sequence: Int, into: ByteArray, offset: Int): Int {
        val index = sequence and mask
        synchronized(lock) {
            if (sequences[index] != sequence) return -1
            val length = lengths[index]
            if (offset + length > into.size) return -1
            System.arraycopy(slots[index], 0, into, offset, length)
            return length
        }
    }

    /** Forgets everything, e.g. after a reconnect re-anchors the sequence. */
    fun clear() {
        synchronized(lock) { sequences.fill(EMPTY) }
    }

    private companion object {
        /** Outside the 16-bit sequence range, so it can never match a request. */
        const val EMPTY = -1
    }
}
