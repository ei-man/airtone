package com.airtone.streaming

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Catches volume-key presses that reached the phone instead of the speakers,
 * undoes them, and sends them on.
 *
 * A music app can climb back over our session at every song change, and
 * nothing reports that; only the stolen press is announced, as a media volume
 * change. It also unmutes a silenced phone, so it is undone either way.
 *
 * With the screen on it acts only when [screenOnToo] (no key filter running)
 * and the phone is held muted, when the phone's own level means nothing.
 *
 * `VOLUME_CHANGED_ACTION` and its extras are hidden constants, spelled out.
 */
class StolenVolumeKeyRedirect(
    private val context: Context,
    /** Whether the phone's own output is being held muted for this session. */
    private val silencing: () -> Boolean,
    /** The media index before muting: `getStreamVolume` reads 0 once muted. */
    indexBeforeMuting: Int,
    /** Also redirect with the screen on; see the class comment. */
    private val screenOnToo: () -> Boolean,
    /** One key step, -1 or +1, applied to the speakers. */
    private val forward: (Int) -> Unit,
    /** Puts our media session back in front so the next press goes straight there. */
    private val reassert: () -> Unit,
    private val log: (String) -> Unit,
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)

    /**
     * The media index as we last left it. Not the broadcast's "previous": the
     * broadcasts coalesce, so a held key would move the speakers only one step.
     */
    private var held: Int = indexBeforeMuting

    /** The index before [parkOffRails] moved it, to put back when redirecting stops. */
    private var parkedFrom: Int? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                VOLUME_CHANGED_ACTION -> onVolumeChanged(intent)
                Intent.ACTION_SCREEN_OFF -> parkOffRails()
                Intent.ACTION_SCREEN_ON -> if (!activeWithScreenOn()) unpark()
            }
        }
    }

    private var registered = false

    fun start() {
        if (registered) return
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter().apply {
                addAction(VOLUME_CHANGED_ACTION)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        registered = true
        if (!power.isInteractive || activeWithScreenOn()) parkOffRails()
    }

    fun stop() {
        if (!registered) return
        runCatching { context.unregisterReceiver(receiver) }
        registered = false
        unpark()
    }

    private fun onVolumeChanged(intent: Intent) {
        if (intent.getIntExtra(EXTRA_STREAM_TYPE, -1) != AudioManager.STREAM_MUSIC) return
        // The broadcast's value: getStreamVolume reads 0 when muted.
        val now = intent.getIntExtra(EXTRA_VALUE, -1)
        val from = held
        if (from < 0 || now == from) return
        if (power.isInteractive && !activeWithScreenOn()) {
            held = now // the user's own change, which later presses start from
            return
        }

        write(from)
        val direction = if (now > from) 1 else -1
        repeat(kotlin.math.abs(now - from)) { forward(direction) }
        reassert()
        log("volume key reached the phone (media $from -> $now); sent to the speakers instead")
    }

    private fun activeWithScreenOn(): Boolean = silencing() && screenOnToo()

    /**
     * A press at either end of the range changes nothing and goes unannounced,
     * so a muted phone's index is kept one step in from the ends.
     */
    private fun parkOffRails() {
        if (!silencing() || parkedFrom != null) return
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val index = held
        val parked = index.coerceIn(1, max - 1)
        if (parked == index) return
        parkedFrom = index
        write(parked)
    }

    private fun unpark() {
        val index = parkedFrom ?: return
        parkedFrom = null
        write(index)
    }

    /** Sets the phone's media index and keeps it muted if it was being held so. */
    private fun write(index: Int) {
        runCatching {
            held = index
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0)
            if (silencing()) audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
        }.onFailure { Log.w(TAG, "could not restore the phone's media volume", it) }
    }

    private companion object {
        const val TAG = "AirTone/volume"
        const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
        const val EXTRA_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        const val EXTRA_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
    }
}
