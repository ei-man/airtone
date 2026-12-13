package com.airtone.capture

import android.content.Context
import android.media.AudioManager
import android.media.AudioRecord
import android.media.projection.MediaProjection
import com.airtone.audio.SystemAudioCapture

/** One projection and mix rate for the entire stream, including live source changes. */
internal class CaptureSession(
    private val context: Context,
    private val initialSource: CaptureSource,
    private val create: (sampleRate: Int, uids: Set<Int>?) -> AudioRecord,
) {
    constructor(context: Context, projection: MediaProjection, source: CaptureSource) :
        this(context, source, { rate, uids -> SystemAudioCapture.create(projection, rate, uids) })

    // Avoid running AudioFlinger's resampler before ours.
    val sampleRate = context.getSystemService(AudioManager::class.java)
        .getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
        ?.toIntOrNull() ?: 48_000

    @Volatile var title = titleOf(initialSource)
        private set

    fun initialRecord(): AudioRecord? = recordFor(initialSource)

    /** The caller hands the running replacement to the audio thread, which releases the old one. */
    fun startReplacement(source: CaptureSource): AudioRecord? {
        val record = recordFor(source) ?: return null
        val recording = runCatching {
            record.startRecording()
            record.recordingState == AudioRecord.RECORDSTATE_RECORDING
        }.getOrDefault(false)
        if (!recording) {
            record.release()
            return null
        }
        title = titleOf(source)
        return record
    }

    private fun recordFor(source: CaptureSource): AudioRecord? {
        val uids = (source as? CaptureSource.Apps)?.let { it.uidsOrNull(context) ?: return null }
        val record = runCatching { create(sampleRate, uids) }.getOrNull() ?: return null
        if (record.state == AudioRecord.STATE_INITIALIZED) return record
        record.release()
        return null
    }

    private fun titleOf(source: CaptureSource): String =
        (source as? CaptureSource.Apps)?.let { it.label(context) }
            ?: CaptureSource.ALL_AUDIO_LABEL
}
