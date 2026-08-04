package com.airtone.dsp

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Apple's reference ALAC encoder.
 *
 * RAOP fixes the packet size at [RAOP_FRAME_SIZE] frames; [encode] expects
 * exactly that many interleaved 16-bit frames per call. Buffers are direct and
 * owned by the caller so the audio thread stays allocation-free.
 *
 * Not thread-safe: one instance belongs to one encode thread.
 */
class AlacEncoder(
    private val frameSize: Int = RAOP_FRAME_SIZE,
    sampleRate: Int = 44100,
    private val channels: Int = 2,
    private val bitDepth: Int = 16,
) : AutoCloseable {

    private var handle: Long

    /** Upper bound on a single encoded frame; size output buffers to this. */
    val maxOutputBytes: Int

    /**
     * `ALACSpecificConfig` in the exact field order RAOP's SDP `a=fmtp:` line
     * expects: frameLength, compatibleVersion, bitDepth, pb, mb, kb,
     * numChannels, maxRun, maxFrameBytes, avgBitRate, sampleRate.
     */
    val config: IntArray

    init {
        NativeLibrary.ensureLoaded()
        handle = nativeCreate(frameSize, sampleRate, channels, bitDepth)
        check(handle != 0L) { "ALAC encoder init failed" }
        maxOutputBytes = nativeMaxOutputBytes(handle)
        config = requireNotNull(nativeConfig(handle)) { "ALAC config unavailable" }
    }

    /** Bytes of PCM consumed per [encode] call. */
    val inputBytesPerFrame: Int = frameSize * channels * (bitDepth / 8)

    /** Allocates a correctly sized, native-order direct input buffer. */
    fun allocateInputBuffer(): ByteBuffer =
        ByteBuffer.allocateDirect(inputBytesPerFrame).order(ByteOrder.nativeOrder())

    /** Allocates a direct output buffer large enough for any single frame. */
    fun allocateOutputBuffer(): ByteBuffer =
        ByteBuffer.allocateDirect(maxOutputBytes).order(ByteOrder.nativeOrder())

    /**
     * Encodes [inBytes] of native-endian interleaved PCM from [input] into
     * [output], returning the encoded byte count.
     */
    fun encode(input: ByteBuffer, inBytes: Int, output: ByteBuffer): Int {
        check(handle != 0L) { "encoder closed" }
        require(input.isDirect && output.isDirect) { "buffers must be direct" }
        val written = nativeEncode(handle, input, inBytes, output)
        check(written >= 0) { "ALAC encode failed ($written)" }
        output.limit(written)
        output.position(0)
        return written
    }

    /** The SDP `a=fmtp:96 ...` parameter list for this encoder. */
    fun fmtpParameters(): String = config.joinToString(" ")

    override fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }

    private external fun nativeCreate(
        frameSize: Int,
        sampleRate: Int,
        channels: Int,
        bitDepth: Int,
    ): Long

    private external fun nativeEncode(
        handle: Long,
        input: ByteBuffer,
        inBytes: Int,
        output: ByteBuffer,
    ): Int

    private external fun nativeConfig(handle: Long): IntArray?
    private external fun nativeMaxOutputBytes(handle: Long): Int
    private external fun nativeDestroy(handle: Long)

    companion object {
        /** Frames per packet mandated by RAOP. */
        const val RAOP_FRAME_SIZE = 352
    }
}
