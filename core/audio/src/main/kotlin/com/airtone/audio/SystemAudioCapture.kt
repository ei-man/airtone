package com.airtone.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection

/**
 * Captures what other apps are playing, via `MediaProjection`. Apps that opt out
 * are silently absent. At the device's mix rate, in float, so ours is the only
 * resampler.
 */
object SystemAudioCapture {

    /**
     * The pipeline's wakeup period: ~16 wakes a second instead of ~125 per
     * packet, the audio path's biggest battery lever. The receiver's buffer
     * absorbs the bursts.
     */
    const val CHUNK_MILLIS = 64

    const val CHANNELS = 2

    /** [matchUids] scopes capture to selected apps; null takes the whole mix. */
    @SuppressLint("MissingPermission") // RECORD_AUDIO is checked before the service starts.
    fun create(projection: MediaProjection, sampleRate: Int, matchUids: Set<Int>? = null): AudioRecord {
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .apply {
                if (matchUids == null) {
                    addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    addMatchingUsage(AudioAttributes.USAGE_GAME)
                    addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                } else {
                    require(matchUids.isNotEmpty())
                    matchUids.forEach { addMatchingUid(it) }
                }
            }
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
        // Headroom for a scheduling hiccup.
        val bufferBytes = maxOf(minBuffer, framesPerChunk(sampleRate) * CHANNELS * 4 * 8)

        return AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(captureConfig)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferBytes)
            .build()
    }

    fun framesPerChunk(sampleRate: Int): Int = sampleRate * CHUNK_MILLIS / 1000
}
