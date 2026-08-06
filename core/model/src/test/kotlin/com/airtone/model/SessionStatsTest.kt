package com.airtone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionStatsTest {

    private fun stats(elapsedMillis: Long, bytesSent: Long) = SessionStats(
        codec = AudioCodec.ALAC,
        sampleRate = 44100,
        elapsedMillis = elapsedMillis,
        packetsSent = 0,
        bytesSent = bytesSent,
        syncsSent = 0,
        timingRequests = 0,
        resendRequests = 0,
        packetsResent = 0,
        resendMisses = 0,
        advertisedLatencyFrames = 88200,
        targetLatencyFrames = 88200,
        bufferOccupancyFrames = 88200,
        driftPpm = 0.0,
        clockCorrectionMillis = 0.0,
        discontinuities = 0,
        reconnects = 0,
        framesDropped = 0,
        roundTripMillis = null,
        framesCaptured = 0,
        capturePeak = 0f,
    )

    @Test
    fun bitrateIsMeasuredAcrossTheInterval() {
        // 100 kB in half a second is 1.6 Mbit/s.
        val rate = bitrateBetween(stats(1_000, 0), stats(1_500, 100_000))
        assertEquals(1_600_000L, rate)
    }

    @Test
    fun bitrateNeedsSomethingToCompareAgainst() {
        assertNull(bitrateBetween(null, stats(1_000, 100)))
    }

    @Test
    fun bitrateIgnoresReadingsThatCannotBeDifferenced() {
        // Two samples from the same instant, and a counter that went backwards
        // because the session restarted between readings.
        assertNull(bitrateBetween(stats(1_000, 0), stats(1_000, 100)))
        assertNull(bitrateBetween(stats(1_000, 500), stats(1_500, 100)))
    }

    @Test
    fun advertisedLatencyConvertsFramesToMillis() {
        assertEquals(2000, stats(0, 0).advertisedLatencyMillis)
    }
}
