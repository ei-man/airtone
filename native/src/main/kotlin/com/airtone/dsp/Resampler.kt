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

    /** Result of one [process] call, packed into a Long to avoid audio-thread allocations. */
    @JvmInline
    value class Progress internal constructor(private val packed: Long) {
        constructor(inputFramesUsed: Int, outputFramesGenerated: Int) : this(
            (inputFramesUsed.toLong() shl 32) or (outputFramesGenerated.toLong() and 0xFFFFFFFFL),
        )

        val inputFramesUsed: Int get() = (packed ushr 32).toInt()
        val outputFramesGenerated: Int get() = (packed and 0xFFFFFFFFL).toInt()
    }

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
        require(inputFrames >= 0 && outputFrameCapacity >= 0) { "frame counts must be non-negative" }
        val bytesPerFrame = channels * Float.SIZE_BYTES
        require(input.capacity() >= inputFrames.toLong() * bytesPerFrame) { "input buffer smaller than inputFrames" }
        require(output.capacity() >= outputFrameCapacity.toLong() * bytesPerFrame) { "output buffer smaller than capacity" }
        val packed = nativeProcess(
            handle, input, inputFrames, output, outputFrameCapacity, ratio, endOfInput,
        )
        check(packed >= 0) { "resample failed" }
        return Progress(packed)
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
