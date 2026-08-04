package com.airtone.protocol

import com.airtone.dsp.AlacEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Turns a packet's worth of interleaved 16-bit PCM into an RTP payload.
 *
 * Only lossless formats are implemented, by design: AAC is never selected even
 * when a receiver advertises it.
 */
interface PayloadEncoder : AutoCloseable {

    /** Largest payload this encoder can emit, for buffer sizing. */
    val maxPayloadBytes: Int

    /** SDP attribute lines describing this format, without the `a=` prefix. */
    val sdpAttributes: List<String>

    /**
     * Encodes [frames] frames of interleaved 16-bit samples from [input] into
     * [output], returning the byte count written.
     */
    fun encode(input: ShortArray, frames: Int, output: ByteArray): Int
}

/**
 * Uncompressed PCM, used when the receiver advertises `cn=0`.
 *
 * Preferred over ALAC because it skips compression entirely: no encoder in the
 * path, and nothing that could alter a sample. Samples go out big-endian, which
 * is what `L16` means in RTP.
 */
class PcmPayloadEncoder(
    private val channels: Int = 2,
    sampleRate: Int = 44_100,
) : PayloadEncoder {

    override val maxPayloadBytes: Int =
        RaopPackets.FRAMES_PER_PACKET * channels * Short.SIZE_BYTES

    override val sdpAttributes: List<String> = listOf("rtpmap:96 L16/$sampleRate/$channels")

    override fun encode(input: ShortArray, frames: Int, output: ByteArray): Int {
        val samples = frames * channels
        var out = 0
        for (i in 0 until samples) {
            val sample = input[i].toInt()
            output[out++] = (sample ushr 8).toByte()
            output[out++] = sample.toByte()
        }
        return out
    }

    override fun close() = Unit
}

/**
 * Apple Lossless, used when the receiver does not offer PCM.
 *
 * Wraps the native encoder verified in M0. The `fmtp` line is generated from
 * the encoder's own config rather than hardcoded, so the two cannot drift.
 */
class AlacPayloadEncoder(
    private val channels: Int = 2,
    sampleRate: Int = 44_100,
) : PayloadEncoder {

    private val encoder = AlacEncoder(
        frameSize = RaopPackets.FRAMES_PER_PACKET,
        sampleRate = sampleRate,
        channels = channels,
    )

    private val inputBuffer: ByteBuffer = encoder.allocateInputBuffer()
    private val outputBuffer: ByteBuffer = encoder.allocateOutputBuffer()

    override val maxPayloadBytes: Int = encoder.maxOutputBytes

    override val sdpAttributes: List<String> = listOf(
        "rtpmap:96 AppleLossless",
        "fmtp:96 ${encoder.fmtpParameters()}",
    )

    override fun encode(input: ShortArray, frames: Int, output: ByteArray): Int {
        // The native encoder reads native-order 16-bit samples from a direct
        // buffer; it emits the big-endian ALAC bitstream itself.
        val shorts = inputBuffer.order(ByteOrder.nativeOrder()).asShortBuffer()
        shorts.clear()
        shorts.put(input, 0, frames * channels)

        val written = encoder.encode(inputBuffer, frames * channels * Short.SIZE_BYTES, outputBuffer)
        outputBuffer.position(0)
        outputBuffer.get(output, 0, written)
        return written
    }

    override fun close() = encoder.close()
}
