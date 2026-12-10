package com.airtone.protocol

import com.airtone.dsp.AlacEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Turns a packet of interleaved 16-bit PCM into an RTP payload; lossless only. */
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

/** Apple Lossless. The `fmtp` line comes from the encoder's config, so they can't drift. */
class AlacPayloadEncoder(
    private val channels: Int = 2,
    sampleRate: Int = 44_100,
) : PayloadEncoder {

    private val encoder = AlacEncoder(
        frameSize = RaopPackets.FRAMES_PER_PACKET,
        sampleRate = sampleRate,
        channels = channels,
    )

    private val inputBuffer: ByteBuffer = encoder.allocateInputBuffer().order(ByteOrder.nativeOrder())
    private val inputShorts = inputBuffer.asShortBuffer()
    private val outputBuffer: ByteBuffer = encoder.allocateOutputBuffer()

    override val maxPayloadBytes: Int = encoder.maxOutputBytes

    override val sdpAttributes: List<String> = listOf(
        "rtpmap:96 AppleLossless",
        "fmtp:96 ${encoder.fmtpParameters()}",
    )

    override fun encode(input: ShortArray, frames: Int, output: ByteArray): Int {
        // The native encoder reads native-order 16-bit samples from a direct
        // buffer; it emits the big-endian ALAC bitstream itself.
        inputShorts.clear()
        inputShorts.put(input, 0, frames * channels)

        val written = encoder.encode(inputBuffer, frames * channels * Short.SIZE_BYTES, outputBuffer)
        outputBuffer.position(0)
        outputBuffer.get(output, 0, written)
        return written
    }

    override fun close() = encoder.close()
}
