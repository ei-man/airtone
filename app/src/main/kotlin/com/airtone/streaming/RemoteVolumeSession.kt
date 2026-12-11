package com.airtone.streaming

import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.util.Log
import kotlin.math.roundToInt

/**
 * A `MediaSession` that takes the volume keys for the receivers:
 * `setPlaybackToRemote` sends them to [VolumeProvider], and the system bar shows
 * the receivers' level.
 *
 * One per service: the keys carry a *delta* the whole group moves by.
 *
 * **Never requests audio focus**, which would pause the app being captured. So
 * a locally playing app can still win the keys; see [reassert] and
 * `StolenVolumeKeyRedirect`.
 */
class RemoteVolumeSession(
    context: Context,
    /** What is captured: "All audio" or the app's name. */
    private var title: String,
    label: String,
    initialLevel: Int,
    private val onStopRequested: () -> Unit,
    /** A signed 0-100 delta to apply to every receiver in the group. */
    private val onGroupDelta: (Int) -> Unit,
) {

    private var currentSteps = levelToSteps(initialLevel)
    private var currentLabel = label

    private val volumeProvider = object : VolumeProvider(
        VOLUME_CONTROL_ABSOLUTE,
        VOLUME_STEPS,
        levelToSteps(initialLevel),
    ) {
        /** A drag in the system dialog, as a delta so it matches a key press. */
        override fun onSetVolumeTo(volume: Int) {
            val clamped = volume.coerceIn(0, VOLUME_STEPS)
            val delta = (clamped - currentSteps) * LEVEL_PER_STEP
            if (delta == 0) return
            currentSteps = clamped
            setCurrentVolume(clamped)
            onGroupDelta(delta)
        }

        /**
         * A key press, -1, 0 or +1. Sent even at the bar's limit: the bar shows
         * the group's mean, and some receivers may not be there yet.
         */
        override fun onAdjustVolume(direction: Int) {
            if (direction == 0) return
            onGroupDelta(direction * LEVEL_PER_STEP)
            // Keep Android's volume bar locked to the real group mean when speakers hit 0 or 100.
            setCurrentVolume(currentSteps)
        }
    }

    private val session = MediaSession(context, "AirTone").apply {
        setPlaybackToRemote(volumeProvider)
        // Documented as no-ops since API 26, yet sessions that get the keys set them.
        @Suppress("DEPRECATION")
        setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
        setCallback(object : MediaSession.Callback() {
            override fun onPlay() = Unit
            override fun onPause() = onStopRequested()
            override fun onStop() = onStopRequested()
        })
        // Only a session that looks like it's playing gets the volume keys.
        setMetadata(metadataFor(label))
        setPlaybackState(playingState())
        isActive = true
    }

    /**
     * Keys from the foss key filter come back in through here, so they step like
     * the media-button route and `FLAG_SHOW_UI` shows the system's own bar.
     */
    private val controller = MediaController(context, session.sessionToken)

    /** One volume-key step, with the system volume panel shown. */
    fun adjustFromKey(direction: Int) {
        runCatching { controller.adjustVolume(direction, AudioManager.FLAG_SHOW_UI) }
            .onFailure { Log.w(TAG, "volume key adjust failed", it) }
    }

    /** Reflects a level set elsewhere (in-app slider, or the receivers themselves). */
    fun updateLevel(level: Int) {
        val steps = levelToSteps(level)
        if (steps == currentSteps) return
        currentSteps = steps
        volumeProvider.setCurrentVolume(steps)
    }

    /** Renames the session, so the bar follows receivers joining and leaving. */
    fun updateLabel(label: String) {
        if (label == currentLabel) return
        currentLabel = label
        runCatching { session.setMetadata(metadataFor(label)) }
            .onFailure { Log.w(TAG, "could not rename the media session", it) }
    }

    /** Follows a change of what is captured. */
    fun updateTitle(title: String) {
        if (title == this.title) return
        this.title = title
        runCatching { session.setMetadata(metadataFor(currentLabel)) }
            .onFailure { Log.w(TAG, "could not retitle the media session", it) }
    }

    /**
     * Moves this session to the front for the volume keys. A session only moves
     * up when it goes from not playing to playing, so pass through PAUSED.
     */
    fun reassert() {
        runCatching {
            session.isActive = true
            session.setPlaybackState(pausedState())
            session.setPlaybackState(playingState())
        }.onFailure { Log.w(TAG, "could not reassert media session", it) }
    }

    fun release() {
        runCatching {
            session.isActive = false
            session.release()
        }.onFailure { Log.w(TAG, "releasing media session", it) }
    }

    private fun metadataFor(label: String): MediaMetadata = MediaMetadata.Builder()
        .putString(MediaMetadata.METADATA_KEY_TITLE, title)
        .putString(MediaMetadata.METADATA_KEY_ARTIST, label)
        .build()

    private fun pausedState(): PlaybackState = PlaybackState.Builder()
        .setActions(PlaybackState.ACTION_STOP or PlaybackState.ACTION_PAUSE)
        .setState(PlaybackState.STATE_PAUSED, 0L, 0f)
        .build()

    private fun playingState(): PlaybackState = PlaybackState.Builder()
        .setActions(PlaybackState.ACTION_STOP or PlaybackState.ACTION_PAUSE)
        .setState(PlaybackState.STATE_PLAYING, 0L, 1.0f)
        .build()

    private companion object {
        const val TAG = "AirTone/volume"

        /**
         * Steps on the system bar. A press moves exactly one, as the bar advances
         * a step optimistically and would jump if we moved further.
         */
        const val VOLUME_STEPS = 25

        const val LEVEL_PER_STEP = 100 / VOLUME_STEPS

        fun levelToSteps(level: Int): Int =
            (level.coerceIn(0, 100) * VOLUME_STEPS / 100.0).roundToInt()
    }
}
