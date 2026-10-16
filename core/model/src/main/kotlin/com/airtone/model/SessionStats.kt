package com.airtone.model

/**
 * What one receiver's link is doing, within a session that may have several.
 *
 * Everything here is counted on that link alone. Anything shared by the whole
 * group — the rate, the depth, the drift lock — lives on [SessionStats].
 */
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
    /** Packets actually re-sent in answer to those requests. */
    val packetsResent: Long,
    /** Requests for packets already evicted from the ring, i.e. asked too late. */
    val resendMisses: Long,
    /**
     * Buffer depth as reported at RECORD, or null when the receiver reported
     * none. Both target receivers report none, so null is the normal case and
     * is shown as such rather than as a number we invented.
     *
     * The one genuinely per-receiver latency figure: what each device said,
     * which is not the same question as how deep we are actually running.
     */
    val advertisedLatencyFrames: Int?,
    /** Handshakes redone after a network loss or an access-point roam. */
    val reconnects: Int,
    /**
     * Audio *this* speaker lost, in frames — measured from the group clock,
     * as the distance it travelled while this receiver was not attached to it.
     *
     * Per receiver because that is what it costs: one speaker reconnecting out
     * of three is a gap on that one and nothing at all on the others.
     */
    val framesDropped: Long,
    /** Measured RTSP round trip, or null before the first keep-alive answered. */
    val roundTripMillis: Double?,
    /**
     * The RTSP channel has stopped answering while audio still flows.
     *
     * Worth showing because it is the one state where the app knowingly keeps
     * streaming to a receiver it cannot talk to: volume and metadata will not
     * get through, and the round trip above reads as unknown.
     */
    val controlChannelDegraded: Boolean = false,
) {
    /**
     * Advertised receiver latency in milliseconds, or null if it said nothing.
     *
     * Takes the rate rather than carrying one, because the rate is the
     * session's and a copy here would be a second field that must always equal
     * the first — which is a field that will one day disagree.
     */
    fun advertisedLatencyMillisAt(sampleRate: Int): Int? =
        advertisedLatencyFrames?.takeIf { sampleRate > 0 }?.let { it * 1000 / sampleRate }
}

/**
 * A point-in-time reading of the running session.
 *
 * Everything here is measured. Where a figure cannot be measured yet — the
 * round trip before the first keep-alive has completed, say — it is null rather
 * than zero, because a zero would be indistinguishable from a real reading.
 */
data class SessionStats(
    /**
     * The rate the whole session streams at. Shared, not per receiver: there is
     * one resampler and one packet, and a receiver at another rate is refused
     * rather than accommodated.
     */
    val sampleRate: Int,
    val elapsedMillis: Long,
    /** Ratio trim being applied right now, in parts per million. */
    val driftPpm: Double,
    /** Total time added or removed by the drift controller since the session began. */
    val clockCorrectionMillis: Double,
    /** Error jumps too large to be drift: each one is an audible fault. */
    val discontinuities: Int,
    val framesCaptured: Long,
    /** Peak level of the captured mix, 0..1. Zero means we are sending silence. */
    val capturePeak: Float,
    /**
     * The depth actually being held, after the buffer-depth setting.
     *
     * Shared, not per receiver, because the depth is a property of the stream:
     * it is the gap between the newest frame sent and the frame SYNC says to
     * play, and every receiver is sent the same packets with the same SYNC.
     * Duplicating it per receiver would show one number N times and invite the
     * copies to disagree.
     */
    val targetLatencyFrames: Int,
    /**
     * How far ahead of the receiver's playback point the newest audio is.
     *
     * This is the target depth plus the drift controller's current error, so a
     * value drifting away from the target is the controller losing the lock.
     * Shared for the same reason as [targetLatencyFrames], and one more: there
     * is exactly one [DriftController], so there is exactly one error.
     */
    val bufferOccupancyFrames: Int,
    /** One entry per receiver in the session, in the order they were added. */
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

/**
 * Power and radio conditions during the session.
 *
 * Separate from [SessionStats] because it is sampled twice a minute rather than
 * twice a second: reading the battery counters is a binder call each, and the
 * numbers do not move fast enough to be worth more.
 */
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
 * Bits per second between two readings, or null if there is nothing to compare
 * against yet.
 *
 * Measured across the sampling interval rather than the whole session, so it
 * reflects what the link is doing now — a session average would hide a stall.
 *
 * Bytes are counted per link, so this takes a [receiverId]; the interval is the
 * session's, since every link is sampled at the same instant. A receiver
 * missing from [previous] joined part-way through the interval and returns
 * null, which is the same "nothing to compare against" as the very first
 * sample rather than a different case.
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
