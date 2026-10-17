package com.airtone.dsp

import java.nio.ByteBuffer

/**
 * Variable-ratio sample rate converter (libsamplerate). The ratio drifts a few
 * ppm to correct clock difference, inaudibly. Not thread-safe.
 */
class Resampler(
    private val channels: Int = 2,
    quality: Quality = Quality.BEST,
) : AutoCloseable {

    enum class Quality(internal val nativeValue: Int) {
        /** ~145 dB SNR. */
        BEST(0),

        /** ~120 dB SNR, roughly a third of the CPU cost. */
        MEDIUM(1),

        /** ~97 dB SNR. */
        FASTEST(2),
    }

    private var handle: Long

    init {
        NativeLibrary.ensureLoaded()
        handle = nativeCreate(channels, quality.nativeValue)
        check(handle != 0L) { "resampler init failed" }
    }

    /** Result of one [process] call, in frames. */
    data class Progress(val inputFramesUsed: Int, val outputFramesGenerated: Int)

    /**
     * Converts interleaved float frames from [input] into [output] at [ratio]
     * (output rate / input rate). Neither buffer is fully consumed in general;
     * the returned counts say how far each advanced.
     */
    fun process(
        input: ByteBuffer,
        inputFrames: Int,
        output: ByteBuffer,
        outputFrameCapacity: Int,
        ratio: Double,
        endOfInput: Boolean = false,
    ): Progress {
        check(handle != 0L) { "resampler closed" }
        require(input.isDirect && output.isDirect) { "buffers must be direct" }
        val packed = nativeProcess(
            handle, input, inputFrames, output, outputFrameCapacity, ratio, endOfInput,
        )
        check(packed >= 0) { "resample failed" }
        return Progress(
            inputFramesUsed = (packed ushr 32).toInt(),
            outputFramesGenerated = (packed and 0xFFFFFFFFL).toInt(),
        )
    }

    override fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }

    private external fun nativeCreate(channels: Int, quality: Int): Long

    private external fun nativeProcess(
        handle: Long,
        input: ByteBuffer,
        inputFrames: Int,
        output: ByteBuffer,
        outputFrameCapacity: Int,
        ratio: Double,
        endOfInput: Boolean,
    ): Long

    private external fun nativeDestroy(handle: Long)
}
