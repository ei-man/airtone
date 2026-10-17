package com.airtone.streaming

import android.content.Context
import android.media.AudioManager
import android.util.Log

/**
 * Mutes this phone's music output while streaming: capture is a tap, not a
 * route, and an app can't redirect another app's audio.
 *
 * **Muting doesn't quieten the capture**, which sits upstream of stream volume.
 * `ADJUST_MUTE` keeps the level for `ADJUST_UNMUTE`. A crash leaves the phone
 * muted; one volume-up press clears it.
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
