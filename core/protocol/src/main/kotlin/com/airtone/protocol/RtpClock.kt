package com.airtone.protocol

/**
 * Arithmetic on the 32-bit RTP frame counter.
 *
 * Anchored to NTP, the counter starts anywhere in the 32-bit space and, at
 * 44.1 kHz, crosses the signed boundary every 13.5 hours: a four-hour session
 * does so ~15% of the time. So:
 *
 * 1. **Never compare timestamps with `<` or `>`**; use [framesBetween].
 * 2. **Never widen before subtracting:** `a.toLong() - b.toLong()` turns a
 *    small gap across the boundary into four billion.
 * 3. **Terminate on equality, not ordering**, as [RaopSession.primeTo] does.
 */
object RtpClock {

    /**
     * [latencyFrames] rounded down to whole packets: audio deeper than a
     * receiver can hold is silently discarded.
     */
    fun alignDown(latencyFrames: Int): Int {
        require(latencyFrames >= 0) { "latency cannot be negative: $latencyFrames" }
        return latencyFrames / RaopPackets.FRAMES_PER_PACKET * RaopPackets.FRAMES_PER_PACKET
    }

    /** Where a joiner starts so priming [alignedLatencyFrames] lands on [groupTimestamp]. */
    fun joinStart(groupTimestamp: Int, alignedLatencyFrames: Int): Int =
        groupTimestamp - alignedLatencyFrames

    /**
     * Wrap-safe frames from [from] to [to]; negative when [to] is behind. In
     * `Int`, which gives the shortest signed distance; widen only the result.
     */
    fun framesBetween(from: Int, to: Int): Int = to - from
}
