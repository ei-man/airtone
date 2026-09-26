package com.airtone.streaming

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.PowerManager
import android.util.Log

/**
 * Catches volume-key presses that reached the phone instead of the speakers,
 * undoes them, and sends them on to the speakers.
 *
 * With the screen off the keys go to the top-ranked playing media session, and
 * [RemoteVolumeSession.reassert] only puts ours there for a while: a music app
 * climbs back over it at every song change (YouTube Music, measured), and no
 * public API reports that happening. Nor does anything in the audio path --
 * playback is gapless, so no player starts or stops. What does get announced is
 * the stolen press itself, as a change to the phone's media volume. That
 * press also unmutes the phone when "silence this phone" is on, since raising
 * a muted stream unmutes it, so it has to be undone either way.
 *
 * With the screen on it only acts when [screenOnToo] says so -- when no key
 * filter is running (the Play build has none; the side-loaded one's needs an
 * accessibility grant) -- and only while the phone is held muted, since a
 * change to the phone's own level is then meaningless rather than possibly
 * deliberate. The system panel may briefly show the phone's bar before ours.
 *
 * `VOLUME_CHANGED_ACTION` and its stream-type extra are hidden constants,
 * broadcast by the platform since API 1 and relied on widely; the strings are
 * spelled out.
 */
class StolenVolumeKeyRedirect(
    private val context: Context,
    /** Whether the phone's own output is being held muted for this session. */
    private val silencing: () -> Boolean,
    /**
     * The phone's media index as it was before this session muted it.
     * `getStreamVolume` reports 0 for a muted stream, so it cannot be read now.
     */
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
     * The phone's media index as we last left it. A press is measured against
     * this rather than the broadcast's "previous" value: the platform coalesces
     * these broadcasts, so a held key arrives as a few that each claim one
     * step, and trusting them moved the speakers one step for a whole hold.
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
        context.registerReceiver(
            receiver,
            IntentFilter().apply {
                addAction(VOLUME_CHANGED_ACTION)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            },
            Context.RECEIVER_NOT_EXPORTED,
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
        // The broadcast's own value, not getStreamVolume: that reports 0 for a
        // muted stream, so our own mute read back as a volume-down press. A
        // coalesced broadcast still carries the latest index; only its
        // "previous" is stale, which is why [held] is the baseline.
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
     * A key press at the end of the phone's range changes nothing, so it would
     * go unannounced and be lost -- along with the chance to reassert. While the
     * phone is muted its index is inaudible, so it is moved one step in from
     * either end for as long as redirecting is on.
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
