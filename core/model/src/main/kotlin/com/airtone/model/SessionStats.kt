package com.airtone.model

/**
 * A point-in-time reading of the running session.
 *
 * Only figures that are actually measured appear here. The stats view also
 * lists retransmissions serviced, buffer occupancy and accumulated clock
 * correction, all of which are produced by machinery that belongs to M5 — those
 * are shown as not yet measured rather than as a zero, because a zero here would
 * be indistinguishable from a real one.
 */
data class SessionStats(
    val codec: AudioCodec,
    val sampleRate: Int,
    val elapsedMillis: Long,
    val packetsSent: Long,
    val bytesSent: Long,
    val syncsSent: Long,
    /** Clock queries answered. Zero means the receiver never engaged. */
    val timingRequests: Long,
    /** Resend requests received. Counted since M2; serviced from M5. */
    val resendRequests: Long,
    /** Receiver buffer depth as reported at RECORD, i.e. advertised not measured. */
    val advertisedLatencyFrames: Int,
    val framesCaptured: Long,
    /** Peak level of the captured mix, 0..1. Zero means we are sending silence. */
    val capturePeak: Float,
) {
    /** Advertised receiver latency in milliseconds. */
    val advertisedLatencyMillis: Int
        get() = if (sampleRate <= 0) 0 else advertisedLatencyFrames * 1000 / sampleRate
}

/**
 * Bits per second between two readings, or null if there is nothing to compare
 * against yet.
 *
 * Measured across the sampling interval rather than the whole session, so it
 * reflects what the link is doing now — a session average would hide a stall.
 */
fun bitrateBetween(previous: SessionStats?, current: SessionStats): Long? {
    if (previous == null) return null
    val millis = current.elapsedMillis - previous.elapsedMillis
    val bytes = current.bytesSent - previous.bytesSent
    if (millis <= 0 || bytes < 0) return null
    return bytes * 8 * 1000 / millis
}
