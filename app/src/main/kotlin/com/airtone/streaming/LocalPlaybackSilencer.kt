package com.airtone.streaming

import android.content.Context
import android.media.AudioManager
import android.util.Log

/**
 * Mutes this phone's own music output while audio is going to the receiver.
 *
 * Capturing with `MediaProjection` is a tap, not a route: the mix keeps playing
 * on the phone as well, so without this the same audio comes out of both, a
 * fraction of a second apart. There is no API to redirect another app's audio —
 * Chromecast avoids the problem by handing the *content* to the receiver (the
 * casting app stops playing locally), and system screen-casting does it with
 * privileged audio routing that replaces the output device. Neither is open to
 * a third-party app, so the local end is all we can act on.
 *
 * **Muting the music stream does not quieten the capture.** Verified on
 * hardware: with `media volume is 0 in range [0..25]` the capture peak was
 * still 0.94, so the playback-capture tap sits upstream of stream volume. If it
 * did not, this whole approach would silence the receiver too.
 *
 * `ADJUST_MUTE` is used rather than setting the level to zero because the
 * system remembers the level for us and `ADJUST_UNMUTE` puts it back.
 *
 * A mute is system state and outlives the process, so a crash mid-session
 * leaves the phone muted. That is deliberately not defended against: one press
 * of volume-up clears it, and the session is over by then, so nothing is
 * intercepting the key.
 */
class LocalPlaybackSilencer(context: Context) {

    private val audio = context.getSystemService(AudioManager::class.java)

    fun silence() = adjust(AudioManager.ADJUST_MUTE, "mute")

    fun restore() = adjust(AudioManager.ADJUST_UNMUTE, "unmute")

    private fun adjust(direction: Int, what: String) {
        runCatching { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0) }
            .onFailure { Log.w(TAG, "could not $what local playback", it) }
    }

    private companion object {
        const val TAG = "AirTone/silencer"
    }
}
