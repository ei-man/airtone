package com.airtone.protocol

/**
 * Arithmetic on the 32-bit RTP frame counter, isolated here so the riskiest
 * part of the group clock can be tested without a device.
 *
 * ### Why every operation has to be wrap-aware
 *
 * The counter is anchored to the NTP clock ([NtpTime.toRtpTimestamp]), so its
 * starting value is effectively a uniform point in the 32-bit space rather than
 * something near zero. At 44100 Hz it crosses the *signed* boundary every 13.5
 * hours and wraps every 27 — a four-hour session crosses with probability ~15%,
 * which is often enough that "it has never happened to me" means nothing.
 *
 * Three rules follow, and every one of them is load-bearing:
 *
 * 1. **Never compare two timestamps with `<` or `>`.** Order is only meaningful
 *    modulo 2^32, so the question is always `(a - b) relop 0` — which is what
 *    [framesBetween] exists to make hard to get wrong.
 * 2. **Never widen before subtracting.** `(a - b).toLong()` is right;
 *    `a.toLong() - b.toLong()` turns a 352-frame gap across the boundary into
 *    four billion.
 * 3. **Terminate on equality, not ordering.** Equality is wrap-immune, which is
 *    why [RaopSession.primeTo] loops until its counter *equals* the target.
 *
 * Frame totals kept for display (`framesCaptured`, `framesDropped`) stay `Long`
 * and are accumulated by `+=`. They are not timestamps and must never be
 * derived from a difference of two, except through [framesBetween].
 */
object RtpClock {

    /**
     * [latencyFrames] rounded down to a whole number of packets.
     *
     * Down, never up: audio timestamped deeper than a receiver can hold is
     * discarded silently, so the direction that errs is the one that asks for
     * less. See [com.airtone.model.BufferDepth].
     */
    fun alignDown(latencyFrames: Int): Int {
        require(latencyFrames >= 0) { "latency cannot be negative: $latencyFrames" }
        return latencyFrames / RaopPackets.FRAMES_PER_PACKET * RaopPackets.FRAMES_PER_PACKET
    }

    /**
     * Where a joiner's counter starts so that priming
     * [alignedLatencyFrames] of silence lands it exactly on [groupTimestamp].
     *
     * Plain `Int` subtraction, which wraps mod 2^32 — precisely RTP semantics.
     */
    fun joinStart(groupTimestamp: Int, alignedLatencyFrames: Int): Int =
        groupTimestamp - alignedLatencyFrames

    /**
     * Wrap-safe frame count from [from] to [to]; negative when [to] is behind.
     *
     * The subtraction is done in `Int` on purpose: the result of `to - from`
     * wraps into the shortest signed distance between the two points on the
     * circle, which is the only interpretation that survives the boundary.
     * Widen the *result* if a caller needs a `Long`, never the operands.
     */
    fun framesBetween(from: Int, to: Int): Int = to - from
}
