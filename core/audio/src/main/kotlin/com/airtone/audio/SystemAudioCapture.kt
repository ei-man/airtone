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

    /**
     * Read chunk, and with it the send burst.
     *
     * A blocking read returns once per chunk, so this is the wakeup period of
     * the entire pipeline: capture, resample, encode and send all happen in one
     * burst and the thread then sleeps. At 352 frames per packet a sender that
     * woke per packet would wake ~125 times a second; at 64 ms it wakes ~16
     * times and sends 8 packets each time, which is the single largest battery
     * lever in the audio path.
     *
     * It costs 64 ms of added latency, which is nothing against a buffer depth
     * measured in seconds, and the receiver's buffer absorbs the burstiness
     * completely — that is what the buffer is for.
     */
    const val CHUNK_MILLIS = 64

    const val CHANNELS = 2

    /**
     * [matchUid] scopes the capture to one app, on uid alone: "stream this app"
     * means everything it plays, and the platform excludes what may not be
     * captured either way. Null takes the whole mix.
     */
    @SuppressLint("MissingPermission") // RECORD_AUDIO is checked before the service starts.
    fun create(projection: MediaProjection, sampleRate: Int, matchUid: Int? = null): AudioRecord {
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .apply {
                if (matchUid == null) {
                    addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    addMatchingUsage(AudioAttributes.USAGE_GAME)
                    addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                } else {
                    addMatchingUid(matchUid)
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
