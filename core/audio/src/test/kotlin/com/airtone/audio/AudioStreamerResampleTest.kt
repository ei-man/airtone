package com.airtone.audio

import com.airtone.dsp.Resampler
import com.airtone.model.AudioSink
import com.airtone.protocol.RtpClock
import com.airtone.protocol.SinkGroup
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioStreamerResampleTest {

    private class RecordingSink(override val sampleRate: Int) : AudioSink {
        override val targetLatencyFrames: Int = RtpClock.alignDown(sampleRate / 2)
        override var nextTimestamp: Int = 0
        val receivedSamples = ArrayList<Short>()

        override fun primeTo(target: Int) {
            nextTimestamp = target
        }

        override fun sendFrames(pcm: ShortArray, frames: Int, rtpTimestamp: Int) {
            for (i in 0 until frames * 2) receivedSamples += pcm[i]
            nextTimestamp = rtpTimestamp + frames
        }
    }

    @Test
    fun `partial resampler consumption drains every input frame without dropping audio`() {
        val channels = 2
        val inputFrames = AudioSink.FRAMES_PER_PACKET * 3 // 1056 frames = 3 whole packets
        val outputCapacity = 200 // Smaller than a chunk so the loop must iterate multiple times.

        val captureBuffer = FloatArray(inputFrames * channels) { i ->
            val frame = i / channels
            (frame % 500) / 1000f
        }
        val inputBuffer = ByteBuffer.allocateDirect(inputFrames * channels * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
        val outputBuffer = ByteBuffer.allocateDirect(outputCapacity * channels * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
        val inFloats = inputBuffer.asFloatBuffer()
        val outFloats = outputBuffer.asFloatBuffer()

        val group = SinkGroup(44_100, RtpClock.alignDown(22_050), startTimestamp = 0)
        val sink = RecordingSink(44_100)
        group.join(sink)
        val packets = PacketAccumulator(channels, group)

        val generated = processResampledChunk(
            captureBuffer = captureBuffer,
            framesRead = inputFrames,
            channels = channels,
            inFloats = inFloats,
            outFloats = outFloats,
            outputFrameCapacity = outputCapacity,
            resample = { remaining, capacity ->
                val take = minOf(remaining, capacity)
                for (i in 0 until take * channels) {
                    outFloats.put(i, inFloats.get(i))
                }
                Resampler.Progress(inputFramesUsed = take, outputFramesGenerated = take)
            },
            onOutput = { out, count -> packets.append(out, count) },
        )

        assertEquals(inputFrames.toLong(), generated)
        assertEquals(inputFrames * channels, sink.receivedSamples.size)
        for (i in sink.receivedSamples.indices) {
            val expected = (captureBuffer[i] * 32767f).roundToInt().toShort()
            assertEquals("sample mismatch at $i", expected, sink.receivedSamples[i])
        }
    }

    @Test
    fun `non-finite samples become silent PCM without affecting valid audio`() {
        val channels = 2
        val frames = AudioSink.FRAMES_PER_PACKET
        val samples = FloatArray(frames * channels) { index ->
            when (index) {
                0 -> Float.NaN
                1 -> Float.POSITIVE_INFINITY
                2 -> Float.NEGATIVE_INFINITY
                3 -> 0.5f
                else -> -0.25f
            }
        }
        val inputBuffer = ByteBuffer.allocateDirect(samples.size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        val outputBuffer = ByteBuffer.allocateDirect(samples.size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
        val inFloats = inputBuffer.asFloatBuffer()
        val outFloats = outputBuffer.asFloatBuffer()

        val group = SinkGroup(44_100, RtpClock.alignDown(22_050), startTimestamp = 0)
        val sink = RecordingSink(44_100)
        group.join(sink)
        val packets = PacketAccumulator(channels, group)

        val generated = processResampledChunk(
            captureBuffer = samples,
            framesRead = frames,
            channels = channels,
            inFloats = inFloats,
            outFloats = outFloats,
            outputFrameCapacity = frames,
            resample = { remaining, _ ->
                for (i in 0 until remaining * channels) outFloats.put(i, inFloats.get(i))
                Resampler.Progress(inputFramesUsed = remaining, outputFramesGenerated = remaining)
            },
            onOutput = { out, count -> packets.append(out, count) },
        )

        assertEquals(frames.toLong(), generated)
        assertEquals(frames * channels, sink.receivedSamples.size)
        assertEquals(0.toShort(), sink.receivedSamples[0])
        assertEquals(0.toShort(), sink.receivedSamples[1])
        assertEquals(0.toShort(), sink.receivedSamples[2])
        assertEquals((0.5f * 32767f).roundToInt().toShort(), sink.receivedSamples[3])
        assertTrue(sink.receivedSamples.drop(4).all { it == (-0.25f * 32767f).roundToInt().toShort() })
    }
}
