package com.airtone.dsp

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Correctness checks for the native DSP layer, run on-device against the real
 * arm64 build.
 *
 * These exist because both failure modes that matter here are silent. A
 * resampler can link and run while producing the wrong frame count, which
 * shows up only as slow drift over hours. An ALAC encoder built without
 * TARGET_RT_LITTLE_ENDIAN byte-swaps nothing on ARM and emits noise, with no
 * error raised anywhere. Neither is caught by "does it load", so both are
 * verified numerically.
 */
@RunWith(AndroidJUnit4::class)
class NativeDspTest {

    @Test
    fun libraryLoadsAndReportsVersion() {
        val version = Resampler.version()
        assertTrue("empty libsamplerate version", version.isNotBlank())
    }

    @Test
    fun resamplesFortyEightToFortyFourPointOne() {
        val inFrames = 48_000
        val ratio = 44_100.0 / 48_000.0

        Resampler(channels = 2, quality = Resampler.Quality.BEST).use { resampler ->
            val input = directFloats(inFrames * 2)
            fillSine(input, inFrames, channels = 2, freqHz = 1_000.0, rateHz = 48_000.0)

            val outCapacity = inFrames + 512
            val output = directFloats(outCapacity * 2)

            val progress = resampler.process(
                input, inFrames, output, outCapacity, ratio, endOfInput = true,
            )

            val expected = (inFrames * ratio).roundToInt()
            val delta = abs(progress.outputFramesGenerated - expected)
            // Sinc converters retain a little filter history, so a few frames
            // either side of the ideal count is correct.
            assertTrue(
                "produced ${progress.outputFramesGenerated} frames, expected ~$expected",
                delta <= 64,
            )
        }
    }

    @Test
    fun resamplerPreservesSignalLevel() {
        val inFrames = 8_192
        val ratio = 44_100.0 / 48_000.0

        Resampler(channels = 1, quality = Resampler.Quality.BEST).use { resampler ->
            val input = directFloats(inFrames)
            fillSine(input, inFrames, channels = 1, freqHz = 1_000.0, rateHz = 48_000.0)

            val output = directFloats(inFrames)
            val progress = resampler.process(
                input, inFrames, output, inFrames, ratio, endOfInput = true,
            )

            // Skip the leading edge, where the filter is still converging.
            val floats = output.asFloatBuffer()
            var sumSquares = 0.0
            val start = 256
            val end = progress.outputFramesGenerated - 256
            for (i in start until end) {
                val v = floats.get(i).toDouble()
                sumSquares += v * v
            }
            val rms = sqrt(sumSquares / (end - start))

            val expected = 0.5 / sqrt(2.0)
            val error = abs(rms - expected) / expected
            assertTrue("RMS $rms deviates ${error * 100}% from $expected", error < 0.02)
        }
    }

    /**
     * Byte-order canary. A 16-bit sine is highly predictable and ALAC should
     * compress it well below raw size. Byte-swapped input would look like
     * noise and land at or above raw size.
     */
    @Test
    fun alacCompressesSineWellBelowRawSize() {
        AlacEncoder().use { encoder ->
            val input = encoder.allocateInputBuffer()
            val output = encoder.allocateOutputBuffer()

            val shorts = input.asShortBuffer()
            for (i in 0 until AlacEncoder.RAOP_FRAME_SIZE) {
                val v = (sin(2.0 * PI * 440.0 * i / 44_100.0) * 12_000).toInt().toShort()
                shorts.put(i * 2, v)
                shorts.put(i * 2 + 1, v)
            }

            val raw = encoder.inputBytesPerFrame
            val encoded = encoder.encode(input, raw, output)

            assertTrue("encoder produced $encoded bytes", encoded > 0)
            assertTrue(
                "ALAC output $encoded of $raw bytes — byte order is probably wrong",
                encoded < raw * 0.6,
            )
        }
    }

    /** Silence is the best case for ALAC and must compress dramatically. */
    @Test
    fun alacCompressesSilence() {
        AlacEncoder().use { encoder ->
            val input = encoder.allocateInputBuffer()
            val output = encoder.allocateOutputBuffer()
            val raw = encoder.inputBytesPerFrame
            val encoded = encoder.encode(input, raw, output)
            assertTrue("silence encoded to $encoded of $raw bytes", encoded < raw / 8)
        }
    }

    /** The fmtp parameters advertised over RTSP come straight from here. */
    @Test
    fun alacConfigMatchesRaopExpectations() {
        AlacEncoder().use { encoder ->
            val c = encoder.config
            assertEquals("frameLength", AlacEncoder.RAOP_FRAME_SIZE, c[0])
            assertEquals("bitDepth", 16, c[2])
            assertEquals("numChannels", 2, c[6])
            assertEquals("sampleRate", 44_100, c[10])
        }
    }

    /**
     * Encoding must be repeatable and stable across many packets: a leak or
     * state corruption in the encoder shows up as growing output or a crash.
     */
    @Test
    fun alacEncodesManyFramesStably() {
        AlacEncoder().use { encoder ->
            val input = encoder.allocateInputBuffer()
            val output = encoder.allocateOutputBuffer()
            val shorts = input.asShortBuffer()
            val raw = encoder.inputBytesPerFrame

            var phase = 0.0
            var maxEncoded = 0
            repeat(2_000) {
                for (i in 0 until AlacEncoder.RAOP_FRAME_SIZE) {
                    val v = (sin(phase) * 12_000).toInt().toShort()
                    phase += 2.0 * PI * 440.0 / 44_100.0
                    shorts.put(i * 2, v)
                    shorts.put(i * 2 + 1, v)
                }
                val encoded = encoder.encode(input, raw, output)
                assertTrue("frame encode failed", encoded > 0)
                maxEncoded = maxOf(maxEncoded, encoded)
            }

            assertTrue(
                "largest frame $maxEncoded exceeded reported max ${encoder.maxOutputBytes}",
                maxEncoded <= encoder.maxOutputBytes,
            )
        }
    }

    private fun directFloats(count: Int): ByteBuffer =
        ByteBuffer.allocateDirect(count * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())

    private fun fillSine(
        buffer: ByteBuffer,
        frames: Int,
        channels: Int,
        freqHz: Double,
        rateHz: Double,
    ) {
        val floats = buffer.asFloatBuffer()
        for (i in 0 until frames) {
            val v = (sin(2.0 * PI * freqHz * i / rateHz) * 0.5).toFloat()
            for (ch in 0 until channels) {
                floats.put(i * channels + ch, v)
            }
        }
    }
}
