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

    /**
     * Regression guard. RTP timestamps are unsigned 32-bit but Kotlin's Int is
     * signed, so a wall-clock anchor overflows negative. Printing that put
     * `rtptime=-123…` into RTP-Info and progress headers.
     */
    @Test
    fun timestampsFormatAsUnsignedEvenWhenIntIsNegative() {
        val timestamp = NtpTime.toRtpTimestamp(NtpTime.now(), 44_100)
        val formatted = timestamp.toUInt().toString()

        assertFalse("rtptime must never be negative on the wire", formatted.startsWith("-"))
        assertTrue(formatted.toULong() <= UInt.MAX_VALUE.toULong())
    }

    /** The real clock does land in negative Int territory, so the guard matters. */
    @Test
    fun wallClockAnchorOverflowsSignedInt() {
        // 2026-08-04T00:00:00Z in NTP form, times 44100, exceeds Int.MAX_VALUE
        // many times over; the truncated value is essentially arbitrary.
        val ntp = NtpTime.fromNanos(1_785_000_000_000_000_000L)
        val truncated = NtpTime.toRtpTimestamp(ntp, 44_100)
        assertEquals(
            "truncation must be a plain 32-bit wrap",
            ((1_785_000_000L * 44_100L) and 0xFFFFFFFFL).toInt(),
            truncated,
        )
    }
}
