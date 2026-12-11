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
 * Holds this phone's music output muted when asked, and catches volume-key
 * presses that reached the phone instead of the speakers, undoes them, and
 * sends them on. Owned by one class because muting and rail-parking emit the
 * same volume/mute broadcasts that stolen-key detection listens to.
 *
 * Muting doesn't quieten the capture, which sits upstream of stream volume.
 * `ADJUST_MUTE` keeps the level for `ADJUST_UNMUTE`.
 *
 * A music app can climb back over our session at every song change, and
 * nothing reports that; only the stolen press is announced, as a media volume
 * or mute change. With the screen on it redirects only when [screenOnToo] (no
 * key filter running) and the phone is held muted, when the phone's own level
 * means nothing.
 *
 * `VOLUME_CHANGED_ACTION`, `STREAM_MUTE_CHANGED_ACTION` and their extras are
 * hidden constants, spelled out.
 */
class StolenVolumeKeyRedirect(
    private val context: Context,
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

    private enum class OriginalVolume { MUTED, ZERO, AUDIBLE }

    private var restore: OriginalVolume? = null
    private val silencing get() = restore != null
    private var selfAdjusting = false

    /**
     * The media index as we last left it. Not the broadcast's "previous": the
     * broadcasts coalesce, so a held key would move the speakers only one step.
     */
    private var held: Int = audio.getStreamVolume(AudioManager.STREAM_MUSIC)

    /** The index before [parkOffRails] moved it, to put back when redirecting stops. */
    private var parkedFrom: Int? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (selfAdjusting) return
            when (intent?.action) {
                VOLUME_CHANGED_ACTION -> onVolumeChanged(intent)
                STREAM_MUTE_CHANGED_ACTION -> onMuteChanged(intent)
                Intent.ACTION_SCREEN_OFF -> parkOffRails()
                Intent.ACTION_SCREEN_ON -> if (!activeWithScreenOn()) unpark()
            }
        }
    }

    private var registered = false

    fun start() {
        if (registered) return
        held = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter().apply {
                addAction(VOLUME_CHANGED_ACTION)
                addAction(STREAM_MUTE_CHANGED_ACTION)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        registered = true
        if (!power.isInteractive || activeWithScreenOn()) parkOffRails()
    }

    /** Mutes or restores the phone immediately, parking off 0/max while held muted. */
    fun setSilencing(enabled: Boolean) {
        if (enabled == silencing) return
        if (enabled) {
            // Read before muting: a muted stream reports its index as 0 while Android keeps its real level.
            val alreadyMuted = audio.isStreamMute(AudioManager.STREAM_MUSIC)
            val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            restore = when {
                alreadyMuted -> OriginalVolume.MUTED
                current == 0 -> OriginalVolume.ZERO
                else -> OriginalVolume.AUDIBLE
            }
            held = current
            mute()
            if (registered && (!power.isInteractive || activeWithScreenOn())) {
                parkOffRails()
            }
        } else {
            val keepMuted = restore != OriginalVolume.AUDIBLE
            restore = null
            unpark()
            if (keepMuted) mute() else unmute()
        }
    }

    fun stop() {
        if (registered) {
            runCatching { context.unregisterReceiver(receiver) }
            registered = false
        }
        if (silencing) {
            setSilencing(false)
        } else {
            unpark()
        }
    }

    private fun onVolumeChanged(intent: Intent) {
        if (intent.getIntExtra(EXTRA_STREAM_TYPE, -1) != AudioManager.STREAM_MUSIC) return
        // The broadcast's value: getStreamVolume reads 0 when muted.
        val now = intent.getIntExtra(EXTRA_VALUE, -1)
        val from = held
        if (from < 0) return
        if (power.isInteractive && !activeWithScreenOn()) {
            // Ignore our own ADJUST_MUTE broadcast reporting 0 while AudioService still holds `from`.
            if (!(silencing && now == 0 && from > 0 && audio.isStreamMute(AudioManager.STREAM_MUSIC))) {
                held = now // the user's own change, which later presses start from
            }
            return
        }
        // When Android reports 0 because our own mute just took effect from a higher index, leave speakers alone.
        if (silencing && now == 0 && from > 1 && audio.isStreamMute(AudioManager.STREAM_MUSIC)) return
        if (now == from) {
            if (silencing && !audio.isStreamMute(AudioManager.STREAM_MUSIC)) {
                mute()
                forward(1)
                reassert()
                log("volume key unmuted the phone at media $from; muted again and sent to the speakers")
            }
            return
        }

        // If the stream started pre-muted, do not overwrite Android's hidden pre-mute level by writing 0.
        if (restore == OriginalVolume.MUTED && from == 0 && now > 0) {
            mute()
            forward(1)
            reassert()
            log("volume key unmuted a pre-muted phone (media -> $now); re-muted and sent to speakers")
            return
        }

        write(from)
        val direction = if (now > from) 1 else -1
        repeat(kotlin.math.abs(now - from)) { forward(direction) }
        reassert()
        log("volume key reached the phone (media $from -> $now); sent to the speakers instead")
    }

    private fun onMuteChanged(intent: Intent) {
        if (intent.getIntExtra(EXTRA_STREAM_TYPE, -1) != AudioManager.STREAM_MUSIC) return
        if (intent.getBooleanExtra(EXTRA_MUTED, true)) return
        if (!silencing || (power.isInteractive && !activeWithScreenOn())) return
        // If the index also moved, VOLUME_CHANGED_ACTION restores and forwards it.
        if (audio.isStreamMute(AudioManager.STREAM_MUSIC) ||
            audio.getStreamVolume(AudioManager.STREAM_MUSIC) != held
        ) {
            return
        }
        mute()
        forward(1)
        reassert()
        log("volume key unmuted the phone at media $held; muted again and sent to the speakers")
    }

    private fun activeWithScreenOn(): Boolean = silencing && screenOnToo()

    /**
     * A press at either end of the range changes nothing and goes unannounced,
     * so a muted phone's index is kept one step in from the ends.
     */
    private fun parkOffRails() {
        // When already muted before streaming began, getStreamVolume reads 0; writing 1 would unmute/overwrite it.
        if (!silencing || parkedFrom != null || restore == OriginalVolume.MUTED) return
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
        selfAdjusting = true
        try {
            runCatching {
                held = index
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0)
                if (silencing) audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
            }.onFailure { Log.w(TAG, "could not restore the phone's media volume", it) }
        } finally {
            selfAdjusting = false
        }
    }

    private fun mute() {
        selfAdjusting = true
        try {
            runCatching { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0) }
                .onFailure { Log.w(TAG, "could not mute local playback", it) }
        } finally {
            selfAdjusting = false
        }
    }

    private fun unmute() {
        selfAdjusting = true
        try {
            runCatching { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0) }
                .onFailure { Log.w(TAG, "could not unmute local playback", it) }
        } finally {
            selfAdjusting = false
        }
    }

    private companion object {
        const val TAG = "AirTone/volume"
        const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
        const val STREAM_MUTE_CHANGED_ACTION = "android.media.STREAM_MUTE_CHANGED_ACTION"
        const val EXTRA_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        const val EXTRA_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        const val EXTRA_MUTED = "android.media.EXTRA_STREAM_VOLUME_MUTED"
    }
}
