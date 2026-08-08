package com.airtone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionStatsTest {

    private fun receiver(id: String) = Receiver(
        id = id,
        displayName = Receiver.displayNameFrom(id),
        host = "192.168.1.2",
        port = 7000,
        capabilities = Capabilities(),
        lastSeenAtMillis = 0L,
    )

    private fun receiverStats(id: String, bytesSent: Long) = ReceiverStats(
        receiver = receiver(id),
        codec = AudioCodec.ALAC,
        packetsSent = 0,
        bytesSent = bytesSent,
        syncsSent = 0,
        timingRequests = 0,
        resendRequests = 0,
        packetsResent = 0,
        resendMisses = 0,
        advertisedLatencyFrames = 88200,
        reconnects = 0,
        framesDropped = 0,
        roundTripMillis = null,
    )

    private fun statsOf(elapsedMillis: Long, vararg receivers: ReceiverStats) = SessionStats(
        sampleRate = 44100,
        elapsedMillis = elapsedMillis,
        driftPpm = 0.0,
        clockCorrectionMillis = 0.0,
        discontinuities = 0,
        framesCaptured = 0,
        capturePeak = 0f,
        targetLatencyFrames = 88000,
        bufferOccupancyFrames = 88000,
        receivers = receivers.toList(),
    )

    private fun stats(elapsedMillis: Long, bytesSent: Long) =
        statsOf(elapsedMillis, receiverStats(SONOS, bytesSent))

    @Test
    fun bitrateIsMeasuredAcrossTheInterval() {
        // 100 kB in half a second is 1.6 Mbit/s.
        val rate = bitrateBetween(stats(1_000, 0), stats(1_500, 100_000), SONOS)
        assertEquals(1_600_000L, rate)
    }

    @Test
    fun bitrateNeedsSomethingToCompareAgainst() {
        assertNull(bitrateBetween(null, stats(1_000, 100), SONOS))
    }

    @Test
    fun bitrateIgnoresReadingsThatCannotBeDifferenced() {
        // Two samples from the same instant, and a counter that went backwards
        // because the session restarted between readings.
        assertNull(bitrateBetween(stats(1_000, 0), stats(1_000, 100), SONOS))
        assertNull(bitrateBetween(stats(1_000, 500), stats(1_500, 100), SONOS))
    }

    /**
     * A receiver that joined mid-stream has no earlier byte count to subtract,
     * so it is the same "nothing to compare against" as the first sample of the
     * session — not a rate measured from zero, which would read as a huge burst
     * for one interval.
     */
    @Test
    fun bitrateNeedsThePreviousReadingToContainTheReceiver() {
        val before = statsOf(1_000, receiverStats(SONOS, 0))
        val after = statsOf(1_500, receiverStats(SONOS, 100_000), receiverStats(DENON, 100_000))

        assertEquals(1_600_000L, bitrateBetween(before, after, SONOS))
        assertNull(bitrateBetween(before, after, DENON))
    }

    /** Each link reports its own bytes, so each has its own rate. */
    @Test
    fun bitrateIsCountedPerReceiver() {
        val before = statsOf(1_000, receiverStats(SONOS, 0), receiverStats(DENON, 0))
        val after = statsOf(1_500, receiverStats(SONOS, 100_000), receiverStats(DENON, 50_000))

        assertEquals(1_600_000L, bitrateBetween(before, after, SONOS))
        assertEquals(800_000L, bitrateBetween(before, after, DENON))
    }

    @Test
    fun advertisedLatencyConvertsFramesToMillis() {
        assertEquals(2000, receiverStats(SONOS, 0).advertisedLatencyMillisAt(44100))
    }

    private companion object {
        const val SONOS = "AABBCCDDEEFF@Kitchen"
        const val DENON = "112233445566@Living Room"
    }
}
