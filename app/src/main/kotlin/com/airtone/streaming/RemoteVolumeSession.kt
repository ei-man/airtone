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
 * A `MediaSession` whose only job is to capture the hardware volume keys and
 * apply them to the receiver instead of the phone's own output.
 *
 * `setPlaybackToRemote` is what makes the system treat volume as belonging to
 * another device: the keys are delivered to [VolumeProvider] rather than
 * changing the local stream, and the system volume dialog shows the receiver's
 * level.
 *
 * **We deliberately never request audio focus.** Focus would pause the very app
 * we are capturing from, which defeats the point. The cost is that when another
 * app is actively playing locally, the system may still route the keys to that
 * app's session instead of ours — key routing is a system decision we can
 * influence but not force. Needs verifying on hardware.
 */
class RemoteVolumeSession(
    context: Context,
    receiverName: String,
    initialLevel: Int,
    private val onStopRequested: () -> Unit,
    private val onVolumeChanged: (Int) -> Unit,
) {

    private var currentSteps = levelToSteps(initialLevel)

    private val volumeProvider = object : VolumeProvider(
        VOLUME_CONTROL_ABSOLUTE,
        VOLUME_STEPS,
        levelToSteps(initialLevel),
    ) {
        /** A slider drag in the system volume dialog. */
        override fun onSetVolumeTo(volume: Int) {
            apply(volume)
        }

        /** A volume key press: direction is -1, 0 or +1. */
        override fun onAdjustVolume(direction: Int) {
            if (direction == 0) return
            apply(currentSteps + direction)
        }
    }

    private val session = MediaSession(context, "AirTone").apply {
        setPlaybackToRemote(volumeProvider)
        // A session only becomes a candidate for media-button and volume-key
        // routing once it declares it handles them. The flags are documented as
        // no-ops since API 26, but the callback is what actually makes the
        // session eligible, and sessions that do get the keys carry both.
        @Suppress("DEPRECATION")
        setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
        setCallback(object : MediaSession.Callback() {
            override fun onPlay() = Unit
            override fun onPause() = onStopRequested()
            override fun onStop() = onStopRequested()
        })
        // A session must look like it is playing something, or the system will
        // not consider it a candidate for the volume keys at all.
        setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, "System audio")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, receiverName)
                .build(),
        )
        setPlaybackState(playingState())
        isActive = true
    }

    /**
     * Our own session, controlled the way the system controls it.
     *
     * Volume keys that reach us outside the media-button route — from the key
     * filter in the side-loaded build — are fed back in through here instead of
     * changing the level directly. Two things fall out of that:
     *
     * - the step is whatever [volumeProvider] says it is, so both routes move
     *   the receiver by exactly the same amount;
     * - `FLAG_SHOW_UI` makes the system show its own volume panel for this
     *   session, which is the only way to get the standard bar. An app cannot
     *   draw that panel itself, and showing the local music bar instead would
     *   display the phone's volume, not the receiver's.
     */
    private val controller = MediaController(context, session.sessionToken)

    /** One volume-key step, with the system volume panel shown. */
    fun adjustFromKey(direction: Int) {
        runCatching { controller.adjustVolume(direction, AudioManager.FLAG_SHOW_UI) }
            .onFailure { Log.w(TAG, "volume key adjust failed", it) }
    }

    /** Reflects a level set elsewhere (in-app slider, or the receiver itself). */
    fun updateLevel(level: Int) {
        val steps = levelToSteps(level)
        if (steps == currentSteps) return
        currentSteps = steps
        volumeProvider.setCurrentVolume(steps)
    }

    /**
     * Re-asserts this session's claim on the volume keys.
     *
     * Session priority follows recent activity, so after a screen lock the app
     * being captured becomes the most recently active session again and takes
     * the keys back. Refreshing the playback state puts us in front again.
     */
    fun reassert() {
        runCatching {
            session.isActive = true
            session.setPlaybackState(playingState())
        }.onFailure { Log.w(TAG, "could not reassert media session", it) }
    }

    fun release() {
        runCatching {
            session.isActive = false
            session.release()
        }.onFailure { Log.w(TAG, "releasing media session", it) }
    }

    private fun apply(steps: Int) {
        val clamped = steps.coerceIn(0, VOLUME_STEPS)
        currentSteps = clamped
        volumeProvider.setCurrentVolume(clamped)
        onVolumeChanged(stepsToLevel(clamped))
    }

    private fun playingState(): PlaybackState = PlaybackState.Builder()
        .setActions(PlaybackState.ACTION_STOP or PlaybackState.ACTION_PAUSE)
        .setState(PlaybackState.STATE_PLAYING, 0L, 1.0f)
        .build()

    private companion object {
        const val TAG = "AirTone/volume"

        /**
         * Steps the system volume UI shows, and the unit a key press moves by.
         *
         * This is deliberately *not* the 0-100 scale used elsewhere. The system
         * bar advances optimistically by one step on a key press and then
         * reconciles with whatever we report; if our step is larger, the bar
         * visibly jumps a second later. Moving exactly one step per press keeps
         * prediction and reality identical. 25 steps is 4% per press.
         */
        const val VOLUME_STEPS = 25

        fun levelToSteps(level: Int): Int =
            (level.coerceIn(0, 100) * VOLUME_STEPS / 100.0).roundToInt()

        fun stepsToLevel(steps: Int): Int =
            (steps.coerceIn(0, VOLUME_STEPS) * 100.0 / VOLUME_STEPS).roundToInt()
    }
}
