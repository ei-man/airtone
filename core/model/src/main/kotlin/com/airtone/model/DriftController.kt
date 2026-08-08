package com.airtone.model

/**
 * Keeps the resampler's output clock locked to the sender's own clock.
 *
 * ### What actually drifts
 *
 * The phone's audio hardware does not run at exactly 48000 Hz and the
 * receiver's does not run at exactly 44100 Hz. Resampling at a fixed
 * 44100/48000 therefore produces output frames at *some* rate near 44100 but
 * not at 44100, and the error accumulates without bound: a few parts per
 * million is several seconds over a four-hour session.
 *
 * What makes that audible is the SYNC packet. Every second we tell the receiver
 * "at NTP time T, play RTP frame X", where X is derived from how many frames we
 * have produced. If frames are produced slightly faster than 44100 per second of
 * real time, that anchor keeps sliding forward and the receiver's buffer drains
 * towards empty; slightly slower and it fills until it overruns. Either way it
 * ends in a dropout, minutes or hours in.
 *
 * ### The error signal
 *
 * The correct rate is defined entirely by our own monotonic clock, because that
 * is the clock the SYNC anchor is expressed in:
 *
 * ```
 * expected frames = elapsed seconds × output sample rate
 * error           = produced − expected      (positive: running fast)
 * ```
 *
 * No measurement of the receiver is needed, and none is available: RAOP has the
 * receiver query *our* clock, never the reverse. The receiver follows our
 * anchor, so all we owe it is an anchor that does not move.
 *
 * Holding that error at zero is the same thing as holding buffer occupancy at
 * the setpoint, since occupancy is the receiver's advertised depth plus this
 * error.
 *
 * ### `AudioRecord.getTimestamp()` was measured, and does not help. Do not retry it.
 *
 * The standing objection to the error signal above is that the frame count is
 * exact but *when it gets read* is not: descheduling moves the clock and not
 * the count, so the reading dips and springs back with nothing physical having
 * moved. `getTimestamp()` answers a different question — a coherent pair of
 * frame position and the instant it was captured, reported from below the app —
 * and the hope was that it would give a clean rate to feed forward and a lag
 * term to subtract.
 *
 * Measured on a Pixel 8 Pro streaming ALAC, off charger, screen off, 99 samples
 * at 1 Hz. It is available on a `MediaProjection` submix — every call returned
 * `SUCCESS` — so the answer is not "it does not work". It is that neither
 * benefit survives contact:
 *
 * - **There is no rate to feed forward.** The derived capture rate was
 *   48000.007 Hz, +0.1 ppm from nominal. The hypothesis assumed something like
 *   48002.3 Hz worth discovering; on this hardware the capture clock simply is
 *   the nominal rate, and a feedforward term would carry no information.
 * - **The lag is chunk-granular, not sample-granular.** `framePosition` minus
 *   frames consumed took exactly two values, 3072 and 4096 frames — 21.3 ms
 *   steps, one chunk apart. It is closer to a one-bit flag for "did an extra
 *   chunk land this cycle" than to a measurement of scheduling lag.
 * - **Subtracting it makes things worse.** It correlates with this controller's
 *   error at r = −0.751 — *negative*, the opposite sign to the proposal — so
 *   the plain subtraction the idea calls for takes the error's standard
 *   deviation from 6.50 ms to 13.96 ms.
 *
 * A variance-minimising fit does reduce the spread, 6.50 ms to 4.30 ms, but the
 * coefficient it wants is −0.581: not a physical constant, just the best scaling
 * of a two-valued flag that happens to share a cause with the error. That is
 * curve-fitting against one run on one device, and it would buy about 2 ms of
 * jitter on a 2000 ms setpoint.
 *
 * So the design above is correct by default and this should not be revisited.
 * If it ever is, the number to beat is an error standard deviation of 6.5 ms
 * with the screen off.
 *
 * ### Why a PI controller and not a step
 *
 * Proportional alone leaves a standing offset: a constant clock difference is a
 * constant error, and correcting it needs a constant ratio trim, which only the
 * integral term can hold. The proportional term pulls an accumulated error back
 * out; the integral term is what learns the actual clock difference and stops it
 * accruing again.
 *
 * Corrections are a few ppm and applied continuously, so no sample is ever
 * dropped or inserted and nothing clicks. That is why libsamplerate's
 * variable-ratio mode was chosen over a fixed-ratio polyphase resampler:
 * swapping it out would break this design, not merely change its quality.
 *
 * Not thread-safe: it belongs to the audio thread that owns the resampler.
 */
class DriftController(
    private val outputSampleRate: Int,
    /** Output rate over input rate, before any correction. */
    val nominalRatio: Double,
    private val proportionalGain: Double = DEFAULT_PROPORTIONAL_GAIN,
    private val integralGain: Double = DEFAULT_INTEGRAL_GAIN,
    /** Hard limit on the trim, as a guard against a bad measurement. */
    private val maxCorrectionPpm: Double = DEFAULT_MAX_CORRECTION_PPM,
    /**
     * An error this large in one step is not drift. Clock error is parts per
     * million; a jump of tens of milliseconds is the capture having stalled or
     * the buffer having overrun, and trimming the ratio to chase it would only
     * bend the pitch of perfectly good audio.
     */
    private val discontinuityMillis: Int = DEFAULT_DISCONTINUITY_MILLIS,
    /** Weight of each new reading in the proportional term. 1.0 disables it. */
    private val errorSmoothing: Double = ERROR_SMOOTHING,
) {

    private var anchored = false
    private var anchorNanos = 0L
    private var anchorOutputFrames = 0L
    private var lastNanos = 0L

    /** Integrated error, in frame-seconds. */
    private var integral = 0.0

    /** Low-passed error driving the proportional term only. */
    private var smoothedErrorSeconds = 0.0

    /** How far ahead (+) or behind (-) the wall clock the output stream is. */
    var errorFrames: Double = 0.0
        private set

    /** The trim currently applied, in parts per million of the nominal ratio. */
    var correctionPpm: Double = 0.0
        private set

    /**
     * Frames added or removed since the session began, relative to running at
     * exactly [nominalRatio]. This is the total clock correction, and it is
     * computed from the two running totals rather than accumulated, so it
     * cannot itself drift.
     */
    var accumulatedCorrectionFrames: Double = 0.0
        private set

    /**
     * Times the error jumped far enough to be a discontinuity rather than
     * drift. Each one is an audible fault somewhere upstream — this is the
     * count a soak is looking for.
     */
    var discontinuities: Int = 0
        private set

    /** Largest absolute error seen since the last [reset], in frames. */
    var peakErrorFrames: Double = 0.0
        private set

    val errorMillis: Double get() = errorFrames * 1000.0 / outputSampleRate

    val accumulatedCorrectionMillis: Double
        get() = accumulatedCorrectionFrames * 1000.0 / outputSampleRate

    /**
     * Folds in the running totals and returns the ratio to resample at next.
     *
     * [inputFrames] and [outputFrames] are cumulative counts for the session,
     * not per-call deltas, so a missed call cannot desynchronise the reckoning.
     */
    fun update(inputFrames: Long, outputFrames: Long, nowNanos: Long): Double {
        accumulatedCorrectionFrames = outputFrames - inputFrames * nominalRatio

        if (!anchored) {
            anchored = true
            anchorNanos = nowNanos
            anchorOutputFrames = outputFrames
            lastNanos = nowNanos
            // Keeps whatever trim has already been learned. After a reconnect
            // the two clocks are still the same two clocks, and dropping back
            // to the nominal ratio would re-accrue the error from scratch.
            return ratioFor(integral * integralGain)
        }

        val elapsedSeconds = (nowNanos - anchorNanos) / 1_000_000_000.0
        val expected = elapsedSeconds * outputSampleRate
        val error = (outputFrames - anchorOutputFrames) - expected

        val deltaSeconds = (nowNanos - lastNanos) / 1_000_000_000.0
        lastNanos = nowNanos

        val discontinuityFrames = discontinuityMillis.toDouble() * outputSampleRate / 1000.0
        if (kotlin.math.abs(error) > discontinuityFrames) {
            // Re-anchor to now, keeping the integral: it holds the learned
            // clock difference, which the discontinuity did not change.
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

        // The proportional term sees a smoothed error, the integral the raw one.
        //
        // Each reading carries a few milliseconds of scheduling jitter -- the
        // capture thread being descheduled between producing frames and reading
        // the clock -- and at this gain 3 ms of jitter is 150 ppm of ratio
        // wobble, which was plainly visible in the first hardware run
        // (-59, +109, +8 ppm on consecutive seconds). It is far too small to
        // hear, but it is noise being fed to the resampler for no reason. The
        // integral needs no such help: integrating averages the jitter away by
        // construction, and filtering it would only add lag to the term that
        // does the real work.
        smoothedErrorSeconds += (errorSeconds - smoothedErrorSeconds) * errorSmoothing

        // Anti-windup: an integral that can demand more than the clamp allows
        // would keep growing while the output is saturated and then take just
        // as long to unwind, overshooting badly.
        val integralLimit = maxCorrectionPpm / 1e6 / integralGain
        integral = integral.coerceIn(-integralLimit, integralLimit)

        return ratioFor(proportionalGain * smoothedErrorSeconds + integralGain * integral)
    }

    /**
     * Drops the position reference without forgetting the learned clock
     * difference. For a *new stream*, whose RTP counter is anchored afresh,
     * against the same two clocks as before.
     *
     * **Not for a reconnect**, though it used to be. The RTP timeline outlives
     * any one receiver now — it is the first anchor plus every frame produced
     * since, whoever happened to be listening — so the error this controller
     * carries *is* that timeline's error against wall time. Forgiving it each
     * time a link came back would leave the step behind permanently, which is
     * exactly the drift this exists to remove, delivered one reconnect at a
     * time.
     */
    fun reanchor() {
        anchored = false
        errorFrames = 0.0
        peakErrorFrames = 0.0
        smoothedErrorSeconds = 0.0
    }

    /** Forgets everything, including the learned clock difference. */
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
        /**
         * Pulls an accumulated error out over roughly twenty seconds. Faster
         * than that starts to be a measurable pitch change on a sustained note;
         * slower lets a transient sit in the buffer long enough to matter.
         */
        const val DEFAULT_PROPORTIONAL_GAIN = 0.05

        /** Learns the standing clock difference over a couple of minutes. */
        const val DEFAULT_INTEGRAL_GAIN = 0.0005

        /**
         * 1000 ppm is 0.1%, under two cents of pitch — inaudible, and far
         * beyond any real crystal error, so the clamp only ever engages on a
         * measurement that was wrong.
         */
        const val DEFAULT_MAX_CORRECTION_PPM = 1000.0

        const val DEFAULT_DISCONTINUITY_MILLIS = 100

        /**
         * Weight of each new reading in the proportional term's error: a
         * ten-second time constant at the once-a-second update rate.
         *
         * Tuned against the phone, not on paper. A quarter-weight filter looked
         * sufficient on a plugged-in device with the screen on (±80 ppm of
         * trim), and then the phone came off the charger and the screen went
         * off and the same code swung **±580 ppm** — the audio thread is
         * scheduled far less predictably once the governor stops holding
         * clocks up, so a chunk arrives tens of milliseconds late and the error
         * reading moves with it.
         *
         * That lateness is a transient lag, not a rate error: the frames did
         * arrive, just later, and chasing it bends the resample ratio for
         * nothing. Signal and noise here have similar amplitude and completely
         * different timescales — real clock drift moves over minutes as the
         * crystal warms — so filtering, not a lower gain, is the right tool.
         * A lower proportional gain would also break the damping, which is set
         * by the ratio of the two gains.
         *
         * At ten seconds the filter's pole is still several times faster than
         * the loop's own natural frequency, so it costs damping margin rather
         * than stability, and it cuts alternating jitter by about nineteen
         * times.
         */
        const val ERROR_SMOOTHING = 0.1
    }
}
