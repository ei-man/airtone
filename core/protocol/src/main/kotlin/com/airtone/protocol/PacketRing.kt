package com.airtone.protocol

/**
 * The last N audio packets, kept verbatim so they can be re-sent on request.
 *
 * A receiver that misses a packet asks for it by sequence number, and it can
 * only ask for something still inside its own buffer — so the ring only has to
 * be as deep as the buffer, not as deep as the session. Anything older has
 * already played or been given up on.
 *
 * Sizing is in packets, rounded up to a power of two so the index is a mask
 * rather than a division: this is written from the audio thread on every single
 * packet.
 *
 * **Every buffer is allocated up front.** [store] copies into a slot that
 * already exists; the audio path must not allocate in steady state.
 *
 * Thread safety: the audio thread stores and the control thread fetches, so
 * both go through one lock. It is essentially always uncontended — a fetch
 * happens only when a packet was actually lost — and the alternative
 * (publishing a slot with ordered volatile writes) would be a race that only
 * shows up as a rare corrupt packet, which is exactly the kind of fault this
 * milestone exists to remove.
 */
class PacketRing(requestedCapacity: Int, private val maxPacketBytes: Int) {

    /** Slots, rounded up to a power of two. */
    val capacity: Int = Integer.highestOneBit(maxOf(1, requestedCapacity - 1)) * 2

    private val mask = capacity - 1
    private val slots = Array(capacity) { ByteArray(maxPacketBytes) }
    private val lengths = IntArray(capacity)

    /**
     * Sequence number held in each slot, or [EMPTY] before it is first written.
     * Checked on fetch: a slot is reused every [capacity] packets, so its
     * contents are only the requested packet if the sequence still matches.
     */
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
