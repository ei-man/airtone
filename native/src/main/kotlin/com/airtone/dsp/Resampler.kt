package com.airtone.dsp

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Variable-ratio sample rate converter (libsamplerate).
 *
 * The ratio passed to [process] is expected to drift by a few ppm around the
 * nominal value: that is how clock difference between the phone's audio mix and
 * the receiver is corrected. The sinc converters interpolate their filter
 * across ratio changes, so continuous small adjustments are inaudible.
 *
 * Not thread-safe: one instance belongs to one audio thread.
 */
class Resampler(
    private val channels: Int = 2,
    quality: Quality = Quality.BEST,
) : AutoCloseable {

    enum class Quality(internal val nativeValue: Int) {
        /** ~145 dB SNR. The default: well beyond 16-bit transparency. */
        BEST(0),

        /** ~120 dB SNR, roughly a third of the CPU cost. */
        MEDIUM(1),

        /** ~97 dB SNR. Fallback for thermally constrained situations only. */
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

    /** Allocates a direct, native-order float buffer for [frames] frames. */
    fun allocateBuffer(frames: Int): FloatBuffer =
        ByteBuffer.allocateDirect(frames * channels * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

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

    /**
     * Jumps straight to [ratio] rather than easing into it. Only for
     * re-anchoring after a reconnect; drift correction must use [process].
     */
    fun setRatio(ratio: Double) {
        check(nativeSetRatio(handle, ratio) == 0) { "setRatio failed" }
    }

    /** Clears filter history. Use when the input stream is discontinuous. */
    fun reset() {
        check(nativeReset(handle) == 0) { "reset failed" }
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

    private external fun nativeSetRatio(handle: Long, ratio: Double): Int
    private external fun nativeReset(handle: Long): Int
    private external fun nativeDestroy(handle: Long)
    private external fun nativeVersion(): String

    companion object {
        /** libsamplerate version string; also proves the .so linked. */
        fun version(): String {
            NativeLibrary.ensureLoaded()
            return Resampler(1, Quality.FASTEST).use { it.nativeVersion() }
        }
    }
}
