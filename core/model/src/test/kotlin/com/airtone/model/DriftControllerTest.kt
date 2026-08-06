package com.airtone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The controller is simulated against a fake clock rather than a real one, so
 * hours of drift can be checked in milliseconds and the results are exact.
 *
 * Each test models the same physical situation: the capture device runs at some
 * true rate that is not quite nominal, the resampler produces
 * `input × ratio` output frames, and wall time advances at exactly one second
 * per second. Convergence means the output rate settles on the output sample
 * rate against that wall clock.
 */
class DriftControllerTest {

    private val outputRate = 44_100
    private val nominalInputRate = 48_000
    private val nominal = outputRate.toDouble() / nominalInputRate

    /**
     * Runs [seconds] of simulated streaming where the capture hardware actually
     * runs [inputPpm] parts per million away from nominal, and returns the
     * controller.
     */
    private fun simulate(
        seconds: Int,
        inputPpm: Double,
        controller: DriftController = DriftController(outputRate, nominal),
    ): DriftController {
        val trueInputRate = nominalInputRate * (1 + inputPpm / 1e6)
        // Frame counts are whole numbers but rates are not, so the fractions are
        // carried rather than truncated each second. Rounding a frame away per
        // second would itself be 23 ppm of fake drift — larger than the effect
        // under test.
        var exactInput = 0.0
        var exactOutput = 0.0
        var inputFrames = 0L
        var outputFrames = 0L
        var ratio = nominal
        var nanos = 0L

        repeat(seconds) {
            nanos += 1_000_000_000L
            // One second of capture at the hardware's real rate.
            exactInput += trueInputRate
            exactOutput += trueInputRate * ratio
            inputFrames = exactInput.toLong()
            outputFrames = exactOutput.toLong()
            ratio = controller.update(inputFrames, outputFrames, nanos)
        }
        return controller
    }

    @Test
    fun `a perfect clock needs no correction`() {
        val controller = simulate(seconds = 600, inputPpm = 0.0)
        assertEquals(0.0, controller.correctionPpm, 1.0)
        assertTrue(
            "error should stay near zero, was ${controller.errorMillis} ms",
            kotlin.math.abs(controller.errorMillis) < 1.0,
        )
    }

    /**
     * The one that matters: a fast capture clock produces too many output
     * frames per second of wall time, and only a standing ratio trim can hold
     * that at zero. Proportional control alone would leave a permanent offset.
     */
    @Test
    fun `a fast capture clock is corrected to a standing trim`() {
        val controller = simulate(seconds = 3_600, inputPpm = 200.0)

        // Producing 200 ppm too fast has to be answered by resampling 200 ppm
        // slower. Sign matters: getting it backwards doubles the drift.
        assertEquals(-200.0, controller.correctionPpm, 15.0)
        assertTrue(
            "an hour of drift should be pulled back inside a few ms, was " +
                "${controller.errorMillis} ms",
            kotlin.math.abs(controller.errorMillis) < 20.0,
        )
    }

    @Test
    fun `a slow capture clock is corrected the other way`() {
        val controller = simulate(seconds = 3_600, inputPpm = -200.0)
        assertEquals(200.0, controller.correctionPpm, 15.0)
        assertTrue(kotlin.math.abs(controller.errorMillis) < 20.0)
    }

    /**
     * Four hours is the design target, and the failure it is meant to catch is
     * a slow leak: an error that grows without bound however small the rate.
     */
    @Test
    fun `error stays bounded over a four hour session`() {
        val controller = simulate(seconds = 4 * 3_600, inputPpm = 120.0)
        assertTrue(
            "error after four hours was ${controller.errorMillis} ms",
            kotlin.math.abs(controller.errorMillis) < 20.0,
        )
        assertEquals(0, controller.discontinuities)
    }

    /**
     * Without correction the same session ends seconds out. This is the
     * comparison the whole mechanism exists for, so it is asserted rather than
     * assumed.
     */
    @Test
    fun `uncorrected drift over four hours is seconds not milliseconds`() {
        val hours = 4.0
        val driftSeconds = hours * 3600 * 120 / 1e6
        assertTrue(
            "120 ppm over four hours is $driftSeconds s of drift",
            driftSeconds > 1.5,
        )
    }

    @Test
    fun `a large jump is reported as a discontinuity rather than chased`() {
        val controller = DriftController(outputRate, nominal)
        var inputFrames = 0L
        var outputFrames = 0L
        var nanos = 0L

        repeat(30) {
            nanos += 1_000_000_000L
            inputFrames += nominalInputRate.toLong()
            outputFrames += outputRate.toLong()
            controller.update(inputFrames, outputFrames, nanos)
        }
        assertEquals(0, controller.discontinuities)

        // Half a second of captured audio simply missing, as an AudioRecord
        // overrun would produce.
        nanos += 1_000_000_000L
        inputFrames += nominalInputRate.toLong() / 2
        outputFrames += outputRate.toLong() / 2
        val ratio = controller.update(inputFrames, outputFrames, nanos)

        assertEquals(1, controller.discontinuities)
        // The ratio must stay sane: a 500 ms error treated as drift would
        // demand an enormous, audible correction.
        assertTrue(
            "ratio $ratio should stay within the clamp of $nominal",
            kotlin.math.abs(ratio / nominal - 1.0) <= DriftController.DEFAULT_MAX_CORRECTION_PPM / 1e6 + 1e-9,
        )
    }

    @Test
    fun `the correction is clamped however large the error looks`() {
        val controller = DriftController(outputRate, nominal, maxCorrectionPpm = 100.0)
        // A capture clock 5000 ppm out is not physically plausible; the clamp is
        // what stops a bad measurement bending the pitch audibly.
        val ratio = simulate(seconds = 600, inputPpm = 5_000.0, controller = controller)
            .let { it.nominalRatio * (1 + it.correctionPpm / 1e6) }
        assertTrue(
            "ratio $ratio exceeded the 100 ppm clamp",
            kotlin.math.abs(ratio / nominal - 1.0) <= 100 / 1e6 + 1e-9,
        )
    }

    /**
     * The capture thread is descheduled between producing frames and reading
     * the clock, so every reading carries a few milliseconds of jitter that is
     * not drift. On hardware, unfiltered, this swung the trim across 170 ppm on
     * consecutive seconds while the underlying clock had not moved at all.
     */
    /**
     * Runs a correct clock but reads it at instants that are late by varying
     * amounts, which is what a descheduled capture thread produces: the frames
     * did arrive, the reading of when simply slipped. Returns the worst trim
     * the controller reached once past its opening transient.
     *
     * The loop is closed — the ratio the controller returns determines the next
     * second's output — because an open loop leaves the integral no way to
     * settle and would wind up against any bias in the jitter, which is an
     * artefact of the harness rather than a property of the controller.
     */
    private fun worstTrimUnderJitter(
        jitterMillis: List<Int>,
        smoothing: Double,
        seconds: Int = 600,
    ): Double {
        val controller = DriftController(outputRate, nominal, errorSmoothing = smoothing)
        var exactInput = 0.0
        var exactOutput = 0.0
        var ratio = nominal
        var nanos = 0L
        var worst = 0.0

        repeat(seconds) { i ->
            nanos += 1_000_000_000L
            exactInput += nominalInputRate.toDouble()
            exactOutput += nominalInputRate * ratio
            val skew = jitterMillis[i % jitterMillis.size] * 1_000_000L
            ratio = controller.update(
                exactInput.toLong(), exactOutput.toLong(), nanos + skew,
            )
            if (i > seconds / 4) worst = maxOf(worst, kotlin.math.abs(controller.correctionPpm))
        }
        return worst
    }

    /** A few milliseconds of slip, which is what a plugged-in phone shows. */
    private val mildJitter = listOf(0, 3, -3, 4, -2, 3, -4, 2, -3, 3, -3, 2)

    /**
     * Ten times worse, which is what the same phone shows off the charger with
     * the screen off: the governor stops holding clocks up and the audio thread
     * is scheduled far less predictably.
     */
    private val heavyJitter = listOf(0, 25, -18, 30, -22, 15, -28, 20, -15, 24, -30, 12)

    @Test
    fun `filtering is what keeps scheduling jitter out of the ratio`() {
        val unfiltered = worstTrimUnderJitter(mildJitter, smoothing = 1.0)
        val filtered = worstTrimUnderJitter(mildJitter, DriftController.ERROR_SMOOTHING)

        // A ratio, not an absolute: the absolute depends on the gains, and
        // tying the test to it would mean retuning the test whenever the
        // controller is tuned.
        assertTrue(
            "filtering should cut the jitter substantially: " +
                "$unfiltered ppm unfiltered, $filtered ppm filtered",
            filtered < unfiltered / 4,
        )
    }

    /**
     * The trim has to stay well inside the clamp even on the bad clock: at the
     * clamp the controller has stopped controlling and real drift would go
     * uncorrected behind the noise.
     */
    @Test
    fun `heavy scheduling jitter still leaves the trim far from the clamp`() {
        val worst = worstTrimUnderJitter(heavyJitter, DriftController.ERROR_SMOOTHING)
        assertTrue(
            "trim reached $worst ppm on a clock that never changed",
            worst < DriftController.DEFAULT_MAX_CORRECTION_PPM / 4,
        )
    }

    /**
     * Noise must not stop it doing its job. Same bad clock, but the capture
     * hardware is genuinely 200 ppm fast underneath it.
     */
    @Test
    fun `real drift is still corrected through heavy jitter`() {
        val controller = DriftController(outputRate, nominal)
        val trueInputRate = nominalInputRate * (1 + 200 / 1e6)
        var exactInput = 0.0
        var exactOutput = 0.0
        var ratio = nominal
        var nanos = 0L

        repeat(3_600) { i ->
            nanos += 1_000_000_000L
            exactInput += trueInputRate
            exactOutput += trueInputRate * ratio
            ratio = controller.update(
                exactInput.toLong(),
                exactOutput.toLong(),
                nanos + heavyJitter[i % heavyJitter.size] * 1_000_000L,
            )
        }

        assertEquals(-200.0, controller.correctionPpm, 60.0)
        assertTrue(
            "error after an hour of noisy drift was ${controller.errorMillis} ms",
            kotlin.math.abs(controller.errorMillis) < 60.0,
        )
    }

    @Test
    fun `accumulated correction is the gap between output and nominal`() {
        val controller = DriftController(outputRate, nominal)
        // One second of input, but a hundred extra output frames.
        controller.update(nominalInputRate.toLong(), outputRate.toLong() + 100, 1_000_000_000L)
        assertEquals(100.0, controller.accumulatedCorrectionFrames, 1e-6)
        assertEquals(100.0 * 1000 / outputRate, controller.accumulatedCorrectionMillis, 1e-6)
    }

    @Test
    fun `re-anchoring keeps the learned clock difference`() {
        val controller = simulate(seconds = 1_800, inputPpm = 150.0)
        val learned = controller.correctionPpm
        controller.reanchor()

        // The first update after a re-anchor only re-establishes the reference,
        // so the trim must still reflect what was learned before it.
        val ratio = controller.update(0, 0, 2_000_000_000_000L)
        assertEquals(learned, (ratio / nominal - 1.0) * 1e6, 1.0)
    }
}
