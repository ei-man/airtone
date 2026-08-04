package com.airtone.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection

/**
 * Captures what other apps are playing, via `MediaProjection`.
 *
 * Only apps that permit capture are included. Apps targeting API 29+ can set
 * `allowAudioPlaybackCapture="false"`, and anything playing protected content
 * is excluded by the system; those streams are silently absent from the mix
 * rather than raising an error.
 *
 * Capture runs at the device's native mix rate and in float, so the only
 * rate conversion in the chain is our own high-quality one. Asking AudioFlinger
 * for 44.1 kHz directly would insert its resampler ahead of ours.
 */
object SystemAudioCapture {

    /** Read chunk. ~20 ms is small enough to stay responsive, large enough to be cheap. */
    const val CHUNK_MILLIS = 20

    const val CHANNELS = 2

    @SuppressLint("MissingPermission") // RECORD_AUDIO is checked before the service starts.
    fun create(projection: MediaProjection, sampleRate: Int): AudioRecord {
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_FLOAT,
        )
        // Several chunks of headroom, so a scheduling hiccup on the streaming
        // thread does not immediately cost us captured audio.
        val bufferBytes = maxOf(minBuffer, framesPerChunk(sampleRate) * CHANNELS * 4 * 8)

        return AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(captureConfig)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferBytes)
            .build()
    }

    fun framesPerChunk(sampleRate: Int): Int = sampleRate * CHUNK_MILLIS / 1000
}
