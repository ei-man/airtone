package com.airtone.protocol

/**
 * 64-bit NTP timestamps: seconds high, binary fraction low. Seeded from wall
 * time, advanced monotonically, so a clock correction can't jump the stream.
 * Unix epoch, not 1900, as real senders do.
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

    /** An NTP timestamp as an RTP frame counter at [sampleRate], truncated to 32 bits. */
    fun toRtpTimestamp(ntp: Long, sampleRate: Int): Int {
        val seconds = ntp ushr 32
        val fraction = ntp and 0xFFFFFFFFL
        return (seconds * sampleRate + ((fraction * sampleRate) ushr 32)).toInt()
    }
}
