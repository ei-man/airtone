package com.airtone.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class NtpTimeTest {

    /** A clock near zero reads as 1900 to a receiver. */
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
    fun splitsNanosIntoSecondsAndBinaryFraction() {
        // 3.5 s: three in the high word, half of 2^32 in the low one.
        assertEquals((3L shl 32) or 0x8000_0000L, NtpTime.fromNanos(3_500_000_000L))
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
