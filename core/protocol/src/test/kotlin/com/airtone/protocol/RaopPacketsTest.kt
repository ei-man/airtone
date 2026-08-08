package com.airtone.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Byte-level checks on the RTP wire formats.
 *
 * Every field here is big-endian and positional; a wrong offset produces a
 * receiver that stays silent or drifts, with nothing logged anywhere. Offsets
 * are asserted explicitly rather than round-tripped through our own reader,
 * which would hide a consistent mistake.
 */
class RaopPacketsTest {

    private fun ByteArray.u8(i: Int) = this[i].toInt() and 0xFF

    private fun ByteArray.be32(i: Int): Long =
        (u8(i).toLong() shl 24) or (u8(i + 1).toLong() shl 16) or
            (u8(i + 2).toLong() shl 8) or u8(i + 3).toLong()

    @Test
    fun audioHeaderHasExpectedLayout() {
        val out = ByteArray(RaopPackets.AUDIO_HEADER_BYTES)
        RaopPackets.writeAudioHeader(
            out, sequence = 0x1234, timestamp = 0x0A0B0C0D, ssrc = 0x11223344, isFirst = false,
        )

        assertEquals(0x80, out.u8(0))
        assertEquals(0x60, out.u8(1))
        assertEquals(0x12, out.u8(2))
        assertEquals(0x34, out.u8(3))
        assertEquals(0x0A0B0C0DL, out.be32(4))
        assertEquals(0x11223344L, out.be32(8))
    }

    /**
     * The marker bit tells the receiver to reset its buffers. Setting it on any
     * packet but the first would cause an audible glitch mid-stream.
     */
    @Test
    fun onlyFirstAudioPacketSetsMarkerBit() {
        val first = ByteArray(RaopPackets.AUDIO_HEADER_BYTES)
        RaopPackets.writeAudioHeader(first, 1, 1, 1, isFirst = true)
        assertEquals(0xE0, first.u8(1))

        val later = ByteArray(RaopPackets.AUDIO_HEADER_BYTES)
        RaopPackets.writeAudioHeader(later, 1, 1, 1, isFirst = false)
        assertEquals(0x60, later.u8(1))
    }

    @Test
    fun sequenceWrapsWithinSixteenBits() {
        val out = ByteArray(RaopPackets.AUDIO_HEADER_BYTES)
        RaopPackets.writeAudioHeader(out, sequence = 0xFFFF, timestamp = 0, ssrc = 0, isFirst = false)
        assertEquals(0xFF, out.u8(2))
        assertEquals(0xFF, out.u8(3))
    }

    /**
     * Layout cross-checked against shairport-sync's reader: bytes 4-7 are the
     * latency-adjusted timestamp, 8-15 the NTP time, 16-19 the current
     * timestamp. Swapping the two timestamps is silent and breaks timing.
     */
    @Test
    fun syncPacketHasExpectedLayout() {
        val packet = RaopPackets.sync(
            timestamp = 100_000,
            latencyFrames = 11_025,
            ntpNow = 0x0102030405060708L,
            isFirst = false,
        )

        assertEquals(RaopPackets.SYNC_BYTES, packet.size)
        assertEquals(0x80, packet.u8(0))
        assertEquals(0xD4, packet.u8(1))
        assertEquals(0x00, packet.u8(2))
        assertEquals(0x07, packet.u8(3))

        assertEquals((100_000 - 11_025).toLong(), packet.be32(4))
        for (i in 0 until 8) assertEquals(i + 1, packet.u8(8 + i))
        assertEquals(100_000L, packet.be32(16))
    }

    @Test
    fun firstSyncPacketIsFlagged() {
        val first = RaopPackets.sync(1, 0, 0, isFirst = true)
        assertEquals(0x90, first.u8(0))

        val later = RaopPackets.sync(1, 0, 0, isFirst = false)
        assertEquals(0x80, later.u8(0))
    }

    /**
     * The receiver derives round-trip delay from these, so its own transmit
     * time must come back untouched in the reference field.
     */
    @Test
    fun timingResponseEchoesRequestTransmitTime() {
        val request = ByteArray(RaopPackets.TIMING_BYTES)
        val origin = byteArrayOf(9, 8, 7, 6, 5, 4, 3, 2)
        origin.copyInto(request, 24)

        val response = RaopPackets.timingResponse(
            request = request,
            receiveNtp = 0x1111111122222222L,
            transmitNtp = 0x3333333344444444L,
        )

        assertEquals(RaopPackets.TIMING_BYTES, response.size)
        assertEquals(0x80, response.u8(0))
        assertEquals(0xD3, response.u8(1))
        assertArrayEquals(origin, response.copyOfRange(8, 16))
        assertEquals(0x11111111L, response.be32(16))
        assertEquals(0x22222222L, response.be32(20))
        assertEquals(0x33333333L, response.be32(24))
        assertEquals(0x44444444L, response.be32(28))
    }

    @Test
    fun recognisesTimingAndResendRequests() {
        val timing = ByteArray(RaopPackets.TIMING_BYTES).also { it[1] = 0xD2.toByte() }
        assertTrue(RaopPackets.isTimingRequest(timing, timing.size))
        assertFalse(RaopPackets.isResendRequest(timing, timing.size))

        val resend = ByteArray(8).also { it[1] = 0xD5.toByte() }
        assertTrue(RaopPackets.isResendRequest(resend, resend.size))
        assertFalse(RaopPackets.isTimingRequest(resend, resend.size))
    }

    /** A truncated datagram must not be mistaken for a timing request. */
    @Test
    fun ignoresShortTimingPackets() {
        val short = ByteArray(8).also { it[1] = 0xD2.toByte() }
        assertFalse(RaopPackets.isTimingRequest(short, short.size))
    }

    /**
     * RTP timestamps are unsigned on the wire and signed in Kotlin, and the
     * counter is anchored to the NTP clock, so half of all sessions start with
     * a negative one. The writer must put the bit pattern out unchanged rather
     * than sign-extending or clamping it.
     */
    @Test
    fun audioHeaderWritesNegativeTimestampsAsUnsignedBits() {
        val out = ByteArray(RaopPackets.AUDIO_HEADER_BYTES)
        RaopPackets.writeAudioHeader(out, sequence = 0, timestamp = -1, ssrc = 0, isFirst = false)

        assertEquals(0xFF, out.u8(4))
        assertEquals(0xFF, out.u8(5))
        assertEquals(0xFF, out.u8(6))
        assertEquals(0xFF, out.u8(7))
        assertEquals(0xFFFFFFFFL, out.be32(4))
    }

    /**
     * `timestamp - latencyFrames` is meant to wrap. A session anchored within
     * one buffer depth of zero — or a joiner started deliberately a depth
     * *behind* the group — produces a playback point below zero, which on the
     * wire is a large unsigned value and is what receivers expect. Widening
     * before subtracting, or clamping at zero, would put the receiver's
     * playback point 27 hours out.
     */
    @Test
    fun syncPlaybackPointWrapsBelowZero() {
        val packet = RaopPackets.sync(
            timestamp = 100,
            latencyFrames = 88_000,
            ntpNow = 0,
            isFirst = false,
        )

        assertEquals(4_294_879_396L, packet.be32(4)) // (100 - 88000) mod 2^32
        assertEquals(100L, packet.be32(16))
    }

    /** The same across the signed boundary, which a 4-hour session has a real chance of crossing. */
    @Test
    fun syncPlaybackPointWrapsAcrossTheSignedBoundary() {
        val timestamp = Int.MIN_VALUE + 176
        val packet = RaopPackets.sync(
            timestamp = timestamp,
            latencyFrames = 88_000,
            ntpNow = 0,
            isFirst = false,
        )

        assertEquals(2_147_483_824L, packet.be32(16))
        assertEquals(2_147_395_824L, packet.be32(4)) // exactly 88000 less
        assertEquals(88_000L, packet.be32(16) - packet.be32(4))
    }
}
