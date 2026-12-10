package com.airtone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The controller against a simulated clock, so hours run in milliseconds: a
 * capture rate slightly off nominal, `input × ratio` output frames, and exact
 * wall time. Converged means the output rate matches the sample rate.
 */
class DriftControllerTest {

    private val outputRate = 44_100
    private val nominalInputRate = 48_000
    private val nominal = outputRate.toDouble() / nominalInputRate

    /** [seconds] of streaming with capture [inputPpm] off nominal. */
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

    /** Only a standing trim holds a fast clock at zero; proportional alone leaves an offset. */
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

    /** Without correction the same session ends seconds out. */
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
     * A correct clock read late by varying amounts, as a descheduled capture
     * thread does (unfiltered, on hardware, this swung the trim 170 ppm). Returns
     * the worst trim after the opening transient. Closed loop, or the integral
     * would wind up against bias in the harness's jitter.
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

    /** Ten times worse: the same phone off the charger with the screen off. */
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

    /** Well inside the clamp even then: at the clamp it stops controlling. */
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
    fun `a discontinuity clears smoothed error so stale lag does not pull pitch`() {
        val controller = DriftController(outputRate, nominal, integralGain = 0.0, errorSmoothing = 0.1)
        var inputFrames = 0L
        var outputFrames = 0L
        var nanos = 0L

        // Warm up at nominal rate.
        controller.update(inputFrames, outputFrames, nanos)
        // Build up a +50 ms smoothed error.
        repeat(10) {
            nanos += 1_000_000_000L
            inputFrames += nominalInputRate.toLong()
            outputFrames += outputRate.toLong() + (if (it == 0) outputRate / 20 else 0)
            controller.update(inputFrames, outputFrames, nanos)
        }
        assertTrue("expected non-zero correction before jump", kotlin.math.abs(controller.correctionPpm) > 1.0)

        // Trigger a >100 ms discontinuity jump.
        nanos += 1_000_000_000L
        inputFrames += nominalInputRate.toLong() / 2
        outputFrames += outputRate.toLong() / 2
        controller.update(inputFrames, outputFrames, nanos)
        assertEquals(1, controller.discontinuities)

        // Next nominal 1 s tick should see zero stale proportional pull.
        nanos += 1_000_000_000L
        inputFrames += nominalInputRate.toLong()
        outputFrames += outputRate.toLong()
        controller.update(inputFrames, outputFrames, nanos)
        assertEquals(0.0, controller.correctionPpm, 1e-6)
    }

    @Test
    fun `accumulated correction is the gap between output and nominal`() {
        val controller = DriftController(outputRate, nominal)
        // One second of input, but a hundred extra output frames.
        controller.update(nominalInputRate.toLong(), outputRate.toLong() + 100, 1_000_000_000L)
        assertEquals(100.0, controller.accumulatedCorrectionFrames, 1e-6)
        assertEquals(100.0 * 1000 / outputRate, controller.accumulatedCorrectionMillis, 1e-6)
    }
}
