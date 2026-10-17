package com.airtone.model

/**
 * Locks the resampler's output to our monotonic clock, which SYNC is stated
 * in. Audio clocks are never quite nominal, and at a fixed ratio a few ppm
 * drains or overruns the receiver's buffer over a long session.
 *
 * ```
 * expected frames = elapsed seconds × output sample rate
 * error           = produced − expected      (positive: running fast)
 * ```
 *
 * `AudioRecord.getTimestamp()` doesn't help: subtracting its lag doubles the
 * error's spread (measured). The number to beat is a 6.5 ms standard
 * deviation with the screen off.
 *
 * PI, as only an integral term holds the constant trim a clock difference
 * needs, applied through libsamplerate's variable ratio so nothing clicks.
 * Not thread-safe.
 */
class DriftController(
    private val outputSampleRate: Int,
    /** Output rate over input rate, before any correction. */
    val nominalRatio: Double,
    private val proportionalGain: Double = DEFAULT_PROPORTIONAL_GAIN,
    private val integralGain: Double = DEFAULT_INTEGRAL_GAIN,
    /** Guards against a bad measurement. */
    private val maxCorrectionPpm: Double = DEFAULT_MAX_CORRECTION_PPM,
    /** A jump this large is a stall, not drift; chasing it would bend the pitch. */
    private val discontinuityMillis: Int = DEFAULT_DISCONTINUITY_MILLIS,
    /** Weight of each new reading in the proportional term. 1.0 disables it. */
    private val errorSmoothing: Double = ERROR_SMOOTHING,
) {

    private var anchored = false
    private var anchorNanos = 0L
    private var anchorOutputFrames = 0L
    private var lastNanos = 0L

    private var integral = 0.0

    /** Low-passed error driving the proportional term only. */
    private var smoothedErrorSeconds = 0.0

    /** How far ahead (+) or behind (-) the wall clock the output stream is. */
    var errorFrames: Double = 0.0
        private set

    /** The trim currently applied, in parts per million of the nominal ratio. */
    var correctionPpm: Double = 0.0
        private set

    /** Frames added or removed against [nominalRatio], from the running totals. */
    var accumulatedCorrectionFrames: Double = 0.0
        private set

    /** Error jumps too big to be drift: each one an audible fault upstream. */
    var discontinuities: Int = 0
        private set

    /** Largest absolute error seen since the last [reset], in frames. */
    var peakErrorFrames: Double = 0.0
        private set

    val errorMillis: Double get() = errorFrames * 1000.0 / outputSampleRate

    val accumulatedCorrectionMillis: Double
        get() = accumulatedCorrectionFrames * 1000.0 / outputSampleRate

    /**
     * Returns the ratio to resample at next. The counts are cumulative, so a
     * missed call loses nothing.
     */
    fun update(inputFrames: Long, outputFrames: Long, nowNanos: Long): Double {
        accumulatedCorrectionFrames = outputFrames - inputFrames * nominalRatio

        if (!anchored) {
            anchored = true
            anchorNanos = nowNanos
            anchorOutputFrames = outputFrames
            lastNanos = nowNanos
            // Keeps the learned trim: the two clocks haven't changed.
            return ratioFor(integral * integralGain)
        }

        val elapsedSeconds = (nowNanos - anchorNanos) / 1_000_000_000.0
        val expected = elapsedSeconds * outputSampleRate
        val error = (outputFrames - anchorOutputFrames) - expected

        val deltaSeconds = (nowNanos - lastNanos) / 1_000_000_000.0
        lastNanos = nowNanos

        val discontinuityFrames = discontinuityMillis.toDouble() * outputSampleRate / 1000.0
        if (kotlin.math.abs(error) > discontinuityFrames) {
            // Re-anchor, keeping the integral's learned clock difference.
            discontinuities++
            anchorNanos = nowNanos
            anchorOutputFrames = outputFrames
            errorFrames = 0.0
            return ratioFor(integral * integralGain)
        }

        errorFrames = error
        if (kotlin.math.abs(error) > peakErrorFrames) peakErrorFrames = kotlin.math.abs(error)

        val errorSeconds = error / outputSampleRate
        if (deltaSeconds > 0) integral += errorSeconds * deltaSeconds

        // Proportional on a smoothed error, integral on the raw one: each
        // reading carries milliseconds of scheduling jitter (3 ms is 150 ppm of
        // wobble at this gain), which integrating already averages away.
        smoothedErrorSeconds += (errorSeconds - smoothedErrorSeconds) * errorSmoothing

        // Anti-windup, or a saturated output would overshoot badly.
        val integralLimit = maxCorrectionPpm / 1e6 / integralGain
        integral = integral.coerceIn(-integralLimit, integralLimit)

        return ratioFor(proportionalGain * smoothedErrorSeconds + integralGain * integral)
    }

    /**
     * Drops the position reference but keeps the learned clock difference, for
     * a new stream anchored afresh.
     *
     * **Not for a reconnect:** the RTP timeline outlives any receiver, and
     * forgiving its error at each reconnect is the drift this exists to remove.
     */
    fun reanchor() {
        anchored = false
        errorFrames = 0.0
        peakErrorFrames = 0.0
        smoothedErrorSeconds = 0.0
    }

    fun reset() {
        reanchor()
        integral = 0.0
        correctionPpm = 0.0
        discontinuities = 0
    }

    /** Positive [demand] means we are running fast, so the ratio must come down. */
    private fun ratioFor(demand: Double): Double {
        val limit = maxCorrectionPpm / 1e6
        val correction = (-demand).coerceIn(-limit, limit)
        correctionPpm = correction * 1e6
        return nominalRatio * (1.0 + correction)
    }

    companion object {
        /** Pulls an error out over ~20 s: faster bends pitch, slower lets it linger. */
        const val DEFAULT_PROPORTIONAL_GAIN = 0.05

        /** Learns the standing clock difference over a couple of minutes. */
        const val DEFAULT_INTEGRAL_GAIN = 0.0005

        /** Under two cents of pitch, and far beyond any real crystal error. */
        const val DEFAULT_MAX_CORRECTION_PPM = 1000.0

        const val DEFAULT_DISCONTINUITY_MILLIS = 100

        /**
         * A ten-second time constant at one update a second.
         *
         * With the screen off, chunks arrive tens of milliseconds late: a lag,
         * not a rate error. Real drift moves over minutes, so filtering is the
         * tool; a lower gain would also upset the damping, set by the ratio of
         * the two gains. The pole stays well above the loop's own frequency.
         */
        const val ERROR_SMOOTHING = 0.1
    }
}
