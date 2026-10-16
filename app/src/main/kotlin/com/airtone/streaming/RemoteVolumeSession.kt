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
 * apply them to the receivers instead of the phone's own output.
 *
 * `setPlaybackToRemote` is what makes the system treat volume as belonging to
 * another device: the keys are delivered to [VolumeProvider] rather than
 * changing the local stream, and the system volume dialog shows the receivers'
 * level.
 *
 * One per **service**, not per receiver. The phone has one set of volume keys
 * and the system shows one bar, so what the keys carry is a *delta* the whole
 * group moves by; [label] and the level shown are the group's, and how each
 * receiver ends up is the service's business.
 *
 * **We deliberately never request audio focus.** Focus would pause the very app
 * we are capturing from, which defeats the point. The cost is that when another
 * app is actively playing locally, the system may still route the keys to that
 * app's session instead of ours — key routing is a system decision we can
 * influence but not force. See [reassert] and `StolenVolumeKeyRedirect`.
 */
class RemoteVolumeSession(
    context: Context,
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
        /**
         * A slider drag in the system volume dialog.
         *
         * Turned into a delta against where the bar was, so a drag and a key
         * press reach the group through exactly the same path and cannot end up
         * meaning different things at the rails.
         */
        override fun onSetVolumeTo(volume: Int) {
            val clamped = volume.coerceIn(0, VOLUME_STEPS)
            val delta = (clamped - currentSteps) * LEVEL_PER_STEP
            if (delta == 0) return
            currentSteps = clamped
            setCurrentVolume(clamped)
            onGroupDelta(delta)
        }

        /**
         * A volume key press: direction is -1, 0 or +1.
         *
         * The delta is emitted even when the bar is already at a rail, because
         * the bar shows the group's *mean*: a mean that rounds to full can
         * still sit above receivers that are not, and swallowing the press
         * would leave them there. [updateLevel] reconciles the bar afterwards
         * with whatever the group actually reached.
         */
        override fun onAdjustVolume(direction: Int) {
            if (direction == 0) return
            onGroupDelta(direction * LEVEL_PER_STEP)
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
        setMetadata(metadataFor(label))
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
     *   the receivers by exactly the same amount;
     * - `FLAG_SHOW_UI` makes the system show its own volume panel for this
     *   session, which is the only way to get the standard bar. An app cannot
     *   draw that panel itself, and showing the local music bar instead would
     *   display the phone's volume, not the receivers'.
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

    /**
     * Moves this session to the front of the system's queue for volume keys.
     *
     * With the screen off the keys go to the highest-priority *playing* session
     * (with it on, the side-loaded build's key filter gets them first). A session
     * moves to the front only when it goes from not playing to playing, so the
     * app being captured -- started after us, or resumed since -- stays in front
     * and the keys change the phone's own volume. Setting PLAYING again changes
     * nothing; passing through PAUSED is what moves us up. Measured on a Pixel 8
     * Pro: YouTube Music ranked above this session, and the keys went to it.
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
        .putString(MediaMetadata.METADATA_KEY_TITLE, "System audio")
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
         * Steps the system volume UI shows, and the unit a key press moves by.
         *
         * This is deliberately *not* the 0-100 scale used elsewhere. The system
         * bar advances optimistically by one step on a key press and then
         * reconciles with whatever we report; if our step is larger, the bar
         * visibly jumps a second later. Moving exactly one step per press keeps
         * prediction and reality identical. 25 steps is 4% per press.
         *
         * With several receivers the bar shows their mean, and the reconciling
         * can move it by less than the press asked for: each receiver clamps at
         * its own rail, so once one of them is at 100 the mean climbs more
         * slowly than the press and the bar visibly snaps back. That is
         * truthful — the group really did compress — and the alternative,
         * freezing the whole group as soon as its loudest member tops out, is
         * worse.
         */
        const val VOLUME_STEPS = 25

        /** One step on the 0-100 scale. Exactly 4, which is why 25 divides it. */
        const val LEVEL_PER_STEP = 100 / VOLUME_STEPS

        fun levelToSteps(level: Int): Int =
            (level.coerceIn(0, 100) * VOLUME_STEPS / 100.0).roundToInt()
    }
}
