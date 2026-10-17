package com.airtone.model

/** One receiver's link; what the group shares is on [SessionStats]. */
data class ReceiverStats(
    val receiver: Receiver,
    val codec: AudioCodec,
    /** 1 or 2 once a RAOP session is up; null for DLNA or before one is. */
    val airPlayVersion: Int? = null,
    val packetsSent: Long,
    val bytesSent: Long,
    val syncsSent: Long,
    /** Clock queries answered. Zero means the receiver never engaged. */
    val timingRequests: Long,
    /** Resend requests received from the receiver. */
    val resendRequests: Long,
    /** Packets re-sent in answer. */
    val packetsResent: Long,
    /** Requests for packets already evicted from the ring, i.e. asked too late. */
    val resendMisses: Long,
    /** Buffer depth reported at RECORD; null, the usual case, if none. */
    val advertisedLatencyFrames: Int?,
    /** Handshakes redone after a network loss or an access-point roam. */
    val reconnects: Int,
    /** Audio *this* speaker lost, in frames, from the group clock while it was detached. */
    val framesDropped: Long,
    /** Measured RTSP round trip, or null before the first keep-alive answered. */
    val roundTripMillis: Double?,
    /** RTSP has stopped answering while audio flows: volume won't get through. */
    val controlChannelDegraded: Boolean = false,
) {
    /** Advertised latency in milliseconds; the rate is the session's. */
    fun advertisedLatencyMillisAt(sampleRate: Int): Int? =
        advertisedLatencyFrames?.takeIf { sampleRate > 0 }?.let { it * 1000 / sampleRate }
}

/** A reading of the running session. Not yet measurable means null, not zero. */
data class SessionStats(
    val sampleRate: Int,
    val elapsedMillis: Long,
    /** Ratio trim being applied right now, in parts per million. */
    val driftPpm: Double,
    /** Total time the drift controller has added or removed. */
    val clockCorrectionMillis: Double,
    /** Error jumps too large to be drift: each one is an audible fault. */
    val discontinuities: Int,
    val framesCaptured: Long,
    /** Peak level of the captured mix, 0..1. Zero means we are sending silence. */
    val capturePeak: Float,
    /** The depth actually held; one for the whole group. */
    val targetLatencyFrames: Int,
    /** The depth plus the drift error: straying from the target means a lost lock. */
    val bufferOccupancyFrames: Int,
    /** In the order added. */
    val receivers: List<ReceiverStats>,
) {
    val targetLatencyMillis: Int
        get() = if (sampleRate <= 0) 0 else targetLatencyFrames * 1000 / sampleRate

    val bufferOccupancyMillis: Int
        get() = if (sampleRate <= 0) 0 else bufferOccupancyFrames * 1000 / sampleRate

    /** Occupancy as a fraction of the target depth; 1.0 is exactly on setpoint. */
    val bufferOccupancyFraction: Float
        get() = if (targetLatencyFrames <= 0) 0f else bufferOccupancyFrames.toFloat() / targetLatencyFrames
}

/** Power and radio conditions, sampled twice a minute: each counter is a binder call. */
data class SessionHealth(
    val batteryPercent: Int,
    val charging: Boolean,
    /** Charge drawn since the session started, or null where the counter is unavailable. */
    val microAmpHoursUsed: Long?,
    /** Extrapolated from the session so far, or null until enough time has passed. */
    val percentPerHour: Double?,
    /** Instantaneous draw for the whole device, positive meaning discharge. */
    val milliAmps: Double?,
    /** `NONE`, `LIGHT`, `MODERATE`, `SEVERE`, … as reported by the platform. */
    val thermalStatus: String,
    /** Our process's CPU use as a percentage of one core, over the session. */
    val cpuPercentOfOneCore: Double,
    val wifiRssiDbm: Int?,
    val wifiLinkSpeedMbps: Int?,
)

/**
 * One link's bits per second between two readings, so a stall shows; null when
 * there is nothing to compare against yet, including a receiver that just joined.
 */
fun bitrateBetween(
    previous: SessionStats?,
    current: SessionStats,
    receiverId: String,
): Long? {
    if (previous == null) return null
    val before = previous.receivers.firstOrNull { it.receiver.id == receiverId } ?: return null
    val now = current.receivers.firstOrNull { it.receiver.id == receiverId } ?: return null
    val millis = current.elapsedMillis - previous.elapsedMillis
    val bytes = now.bytesSent - before.bytesSent
    if (millis <= 0 || bytes < 0) return null
    return bytes * 8 * 1000 / millis
}
