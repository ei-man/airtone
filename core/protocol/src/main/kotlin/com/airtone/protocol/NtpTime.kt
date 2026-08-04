package com.airtone.protocol

/**
 * 64-bit NTP timestamps: seconds in the high 32 bits, binary fraction in the
 * low 32.
 *
 * The clock is seeded from wall time but advanced by a monotonic source, which
 * gives both properties we need. Magnitude matters because receivers compare
 * our timestamps against their own clock, and a clock starting near zero looks
 * like 1900; every working RAOP sender reports seconds since the Unix epoch, so
 * we do too. Monotonicity matters because a wall-clock correction mid-session
 * would otherwise jump the stream's timebase.
 *
 * Note this is not true NTP: the 1900 epoch offset is deliberately omitted, to
 * match what real senders put on the wire.
 */
object NtpTime {

    private val baseNanos = System.nanoTime()
    private val baseEpochNanos = System.currentTimeMillis() * 1_000_000L

    /** Current time as a 64-bit NTP value. */
    fun now(): Long = fromNanos(baseEpochNanos + (System.nanoTime() - baseNanos))

    fun fromNanos(nanos: Long): Long {
        val seconds = nanos / 1_000_000_000L
        val remainder = nanos % 1_000_000_000L
        // (remainder / 1e9) * 2^32, kept in integer arithmetic.
        val fraction = (remainder shl 32) / 1_000_000_000L
        return (seconds shl 32) or (fraction and 0xFFFFFFFFL)
    }

    fun toNanos(ntp: Long): Long {
        val seconds = ntp ushr 32
        val fraction = ntp and 0xFFFFFFFFL
        return seconds * 1_000_000_000L + (fraction * 1_000_000_000L shr 32)
    }

    /**
     * Converts an NTP timestamp to an RTP frame counter at [sampleRate].
     *
     * Senders derive the stream's initial RTP timestamp this way so that the
     * two clocks describe the same instant, rather than starting the frame
     * counter at an arbitrary value. Truncation to 32 bits is intended: RTP
     * timestamps are 32-bit and wrap.
     */
    fun toRtpTimestamp(ntp: Long, sampleRate: Int): Int {
        val seconds = ntp ushr 32
        val fraction = ntp and 0xFFFFFFFFL
        return (seconds * sampleRate + ((fraction * sampleRate) ushr 32)).toInt()
    }
}
