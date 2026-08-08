package com.airtone.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The group clock's arithmetic, which is the part of multi-receiver streaming
 * that cannot be checked by listening to it.
 *
 * A misaligned depth or a widened subtraction both produce a session that
 * handshakes, primes and then hangs or slides — nothing logs, and the failure
 * only shows up after hours of a soak. These cases are cheap; that one is not.
 */
class RtpClockTest {

    @Test
    fun `alignment rounds the depth down to whole packets`() {
        // The 2 s default at 44100: 88200 is 250.57 packets, so 250 of them.
        assertEquals(88_000, RtpClock.alignDown(88_200))
        assertEquals(0, 88_000 % RaopPackets.FRAMES_PER_PACKET)

        // BufferDepth.MINIMUM_FRAMES, which is still a dozen packets after it.
        assertEquals(4_224, RtpClock.alignDown(4_400))
        assertEquals(12, 4_224 / RaopPackets.FRAMES_PER_PACKET)
    }

    @Test
    fun `an already aligned depth is left alone`() {
        assertEquals(88_000, RtpClock.alignDown(88_000))
        assertEquals(0, RtpClock.alignDown(0))
    }

    /**
     * The whole point of the alignment: priming from [RtpClock.joinStart] has to
     * land on the group's timestamp *exactly*, because the loop that does it
     * terminates on equality. One frame out and it never stops.
     */
    @Test
    fun `priming from the join start lands exactly on the group timestamp`() {
        val group = 1_234_567
        val depth = RtpClock.alignDown(88_200)

        var counter = RtpClock.joinStart(group, depth)
        var packets = 0
        while (counter != group) {
            counter += RaopPackets.FRAMES_PER_PACKET
            packets++
            assertTrue("priming overran the target", packets <= 1_000)
        }
        assertEquals(250, packets)
    }

    @Test
    fun `the join start is the group timestamp minus the depth even across zero`() {
        // A group anchored just after the wrap, so a joiner starts before it.
        assertEquals(100 - 88_000, RtpClock.joinStart(100, 88_000))

        // And across the signed boundary, where widening would give ~4 billion.
        val start = RtpClock.joinStart(Int.MIN_VALUE + 176, 88_000)
        assertEquals(88_000, RtpClock.framesBetween(start, Int.MIN_VALUE + 176))
    }

    @Test
    fun `frames between two ordinary timestamps is their difference`() {
        assertEquals(352, RtpClock.framesBetween(1_000, 1_352))
    }

    /** A target already passed is behind us, not four billion frames ahead. */
    @Test
    fun `frames between is negative for a stale target`() {
        assertEquals(-352, RtpClock.framesBetween(1_352, 1_000))
        assertTrue(RtpClock.framesBetween(1_352, 1_000) <= 0)
    }

    /**
     * The counter is anchored to the NTP clock, so it starts anywhere in the
     * 32-bit space and crosses the signed boundary every 13.5 hours at 44100 Hz.
     * Comparing with `<` or widening before subtracting both break exactly here.
     */
    @Test
    fun `frames between straddles the signed boundary`() {
        val before = Int.MAX_VALUE - 100
        val after = Int.MIN_VALUE + 251 // 352 frames later, one packet on.
        assertEquals(352, RtpClock.framesBetween(before, after))
        assertEquals(-352, RtpClock.framesBetween(after, before))

        // What the wrong version would have said.
        assertEquals(-4_294_966_944L, after.toLong() - before.toLong())
    }

    @Test
    fun `frames between straddles the unsigned wrap at zero`() {
        assertEquals(352, RtpClock.framesBetween(-176, 176))
        assertEquals(-352, RtpClock.framesBetween(176, -176))
    }

    /** Equality is the one relation the wrap cannot corrupt. */
    @Test
    fun `frames between is zero only at the same point`() {
        assertEquals(0, RtpClock.framesBetween(Int.MIN_VALUE, Int.MIN_VALUE))
        assertEquals(0, RtpClock.framesBetween(Int.MAX_VALUE, Int.MAX_VALUE))
    }
}
