package com.airtone.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class NtpTimeTest {

    /**
     * Receivers compare our timestamps against their own clock. A clock
     * starting near zero reads as 1900 and is not something a receiver can
     * reconcile, so the magnitude has to be wall-clock-like.
     */
    @Test
    fun reportsWallClockMagnitude() {
        val seconds = NtpTime.now() ushr 32
        val nowSeconds = System.currentTimeMillis() / 1000
        assertTrue(
            "NTP seconds $seconds is not close to wall clock $nowSeconds",
            abs(seconds - nowSeconds) < 5,
        )
    }

    @Test
    fun advancesMonotonically() {
        val first = NtpTime.now()
        Thread.sleep(5)
        val second = NtpTime.now()
        assertTrue("clock went backwards", second > first)
    }

    @Test
    fun convertsNanosRoundTrip() {
        val nanos = 1_234_567_890_123_456L
        val restored = NtpTime.toNanos(NtpTime.fromNanos(nanos))
        // The 32-bit fraction limits resolution to ~0.23 ns; a microsecond of
        // tolerance is far tighter than anything the protocol needs.
        assertTrue("round trip drifted", abs(restored - nanos) < 1_000)
    }

    @Test
    fun rtpTimestampAdvancesAtSampleRate() {
        val start = NtpTime.fromNanos(1_000_000_000L)
        val oneSecondLater = NtpTime.fromNanos(2_000_000_000L)

        val delta = NtpTime.toRtpTimestamp(oneSecondLater, 44_100) -
            NtpTime.toRtpTimestamp(start, 44_100)

        assertEquals(44_100, delta)
    }
}
