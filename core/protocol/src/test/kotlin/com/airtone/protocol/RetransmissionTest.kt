package com.airtone.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The retransmit path end to end, without a receiver: parse a request, pull the
 * packet back out of the ring, and check the wrapper the reply goes out in.
 */
class RetransmissionTest {

    /** `0x80 0xd5`, control sequence, first missing seq, count. */
    private fun resendRequest(first: Int, count: Int) = byteArrayOf(
        0x80.toByte(), 0xd5.toByte(),
        0x00, 0x01,
        (first ushr 8).toByte(), first.toByte(),
        (count ushr 8).toByte(), count.toByte(),
    )

    @Test
    fun `a resend request is recognised and decoded`() {
        val request = resendRequest(first = 4_242, count = 3)
        assertTrue(RaopPackets.isResendRequest(request, request.size))
        assertEquals(4_242, RaopPackets.resendFirstSequence(request))
        assertEquals(3, RaopPackets.resendCount(request, request.size))
    }

    /** Sequence numbers are 16-bit unsigned; a signed byte read gets this wrong. */
    @Test
    fun `a high sequence number decodes unsigned`() {
        val request = resendRequest(first = 0xFFFE, count = 0x0102)
        assertEquals(0xFFFE, RaopPackets.resendFirstSequence(request))
        assertEquals(0x0102, RaopPackets.resendCount(request, request.size))
    }

    @Test
    fun `sync and timing packets are not mistaken for resend requests`() {
        val sync = RaopPackets.sync(1_000, 88_200, 0L, isFirst = true)
        assertFalse(RaopPackets.isResendRequest(sync, sync.size))
    }

    /** A malformed count must mean "one packet", never "none". */
    @Test
    fun `a truncated request still asks for one packet`() {
        val truncated = byteArrayOf(0x80.toByte(), 0xd5.toByte(), 0x00, 0x01, 0x10, 0x00)
        assertEquals(1, RaopPackets.resendCount(truncated, truncated.size))
    }

    @Test
    fun `a stored packet comes back byte for byte`() {
        val ring = PacketRing(requestedCapacity = 8, maxPacketBytes = 32)
        val packet = ByteArray(20) { (it * 7).toByte() }
        ring.store(sequence = 100, packet = packet, length = 20)

        val into = ByteArray(40)
        val length = ring.fetch(100, into, RaopPackets.RETRANSMIT_HEADER_BYTES)

        assertEquals(20, length)
        assertArrayEquals(
            packet,
            into.copyOfRange(
                RaopPackets.RETRANSMIT_HEADER_BYTES,
                RaopPackets.RETRANSMIT_HEADER_BYTES + 20,
            ),
        )
    }

    /**
     * Capacity is rounded up to a power of two so the index is a mask. A ring
     * that silently held fewer slots than asked for would drop packets the
     * receiver could still have used.
     */
    @Test
    fun `capacity rounds up to a power of two`() {
        assertEquals(256, PacketRing(250, 16).capacity)
        assertEquals(256, PacketRing(256, 16).capacity)
        assertEquals(512, PacketRing(257, 16).capacity)
    }

    @Test
    fun `a packet older than the ring is reported missing rather than wrong`() {
        val ring = PacketRing(requestedCapacity = 4, maxPacketBytes = 8)
        repeat(12) { i ->
            ring.store(i, ByteArray(8) { i.toByte() }, 8)
        }

        val into = ByteArray(16)
        // Overwritten four packets ago, and its slot now holds sequence 8.
        assertEquals(-1, ring.fetch(4, into, 0))
        // Still present.
        assertEquals(8, ring.fetch(11, into, 0))
        assertEquals(11.toByte(), into[0])
    }

    /**
     * The dangerous failure: slot reuse returning the *wrong* packet rather
     * than nothing. A receiver told "here is sequence 4" and handed sequence 8
     * would play the wrong audio, which is worse than the gap.
     */
    @Test
    fun `a reused slot never returns another packet's contents`() {
        val ring = PacketRing(requestedCapacity = 4, maxPacketBytes = 4)
        ring.store(0, byteArrayOf(1, 1, 1, 1), 4)
        ring.store(4, byteArrayOf(2, 2, 2, 2), 4) // same slot as 0

        val into = ByteArray(4)
        assertEquals(-1, ring.fetch(0, into, 0))
        assertEquals(4, ring.fetch(4, into, 0))
        assertArrayEquals(byteArrayOf(2, 2, 2, 2), into)
    }

    @Test
    fun `the retransmit wrapper announces itself as a resend response`() {
        val out = ByteArray(RaopPackets.RETRANSMIT_HEADER_BYTES + 12)
        RaopPackets.writeRetransmitHeader(out)

        assertEquals(0x80.toByte(), out[0])
        // 0x56 with the marker bit: what receivers match on.
        assertEquals(0xd6.toByte(), out[1])
    }

    @Test
    fun `clearing the ring forgets everything`() {
        val ring = PacketRing(requestedCapacity = 4, maxPacketBytes = 4)
        ring.store(7, byteArrayOf(9, 9, 9, 9), 4)
        assertEquals(4, ring.fetch(7, ByteArray(4), 0))
        ring.clear()
        assertEquals(-1, ring.fetch(7, ByteArray(4), 0))
    }
}
