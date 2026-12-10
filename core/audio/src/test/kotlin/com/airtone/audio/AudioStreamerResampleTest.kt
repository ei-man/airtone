package com.airtone.audio

import com.airtone.dsp.Resampler
import com.airtone.model.AudioSink
import com.airtone.protocol.RtpClock
import com.airtone.protocol.SinkGroup
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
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

        var passes = 0
        val generated = processResampledChunk(
            captureBuffer = captureBuffer,
            framesRead = inputFrames,
            channels = channels,
            inFloats = inFloats,
            outFloats = outFloats,
            outputFrameCapacity = outputCapacity,
            resample = { remaining, capacity ->
                passes++
                val take = minOf(remaining, capacity)
                for (i in 0 until take * channels) {
                    outFloats.put(i, inFloats.get(i))
                }
                Resampler.Progress(inputFramesUsed = take, outputFramesGenerated = take)
            },
            onOutput = { out, count -> packets.append(out, count) },
        )

        assertEquals(inputFrames.toLong(), generated)
        assertEquals(6, passes)
        assertEquals(inputFrames * channels, sink.receivedSamples.size)
        for (i in sink.receivedSamples.indices) {
            val expected = (captureBuffer[i] * 32767f).roundToInt().toShort()
            assertEquals("sample mismatch at $i", expected, sink.receivedSamples[i])
        }
    }
}
