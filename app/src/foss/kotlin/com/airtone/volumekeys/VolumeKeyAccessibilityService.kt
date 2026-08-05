package com.airtone.volumekeys

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import com.airtone.AirToneApplication

/**
 * Intercepts the hardware volume keys and applies them to the receiver.
 *
 * A `MediaSession` with `setPlaybackToRemote` already handles the keys almost
 * everywhere, and is the mechanism that should be preferred. It has exactly one
 * gap: Android gives volume keys to the *foreground* app's own media session,
 * so while the app being captured is on screen its keys go to local playback.
 * There is no API to override that ordering. Filtering key events before the
 * media-session layer sees them is the only remaining route.
 *
 * The press is handed back to that same media session rather than changing the
 * receiver volume directly, so both routes move by the same step and both raise
 * the system volume panel. See `StreamingController.adjustVolume`.
 *
 * This is deliberately narrow, because a key filter is a system-wide hook:
 *
 * - It consumes **only** volume up/down, and only while a session is actually
 *   streaming. At any other time every key passes straight through, so the
 *   phone behaves exactly as it would without this service installed.
 * - It reads no screen content and subscribes to no accessibility events.
 * - It exists only in the side-loaded build. See [VolumeKeyInterception].
 */
class VolumeKeyAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())

    /**
     * The volume key currently held down, if we are repeating on it.
     *
     * A key filter sees the raw press, and nothing synthesises repeats for a
     * held volume key at this level — the platform's own repeat handling lives
     * further down, in the code we are pre-empting. So auto-repeat is ours to
     * produce. This also records which key we took responsibility for, so the
     * matching release is consumed too and the system never sees half a press.
     */
    private var heldKeyCode: Int? = null

    private val repeat = object : Runnable {
        override fun run() {
            val keyCode = heldKeyCode ?: return
            // A session that ended mid-press stops the repeat; the key itself
            // stays consumed until it is released.
            if (!adjust(keyCode)) return
            handler.postDelayed(this, REPEAT_INTERVAL_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Declared in XML too, but setting it here means the service still
        // works if the config is ever edited without this flag.
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        }
        Log.i(TAG, "volume key interception active")
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        if (keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return false
        }

        return when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                // Repeats, should the framework ever send them, are ignored:
                // the timer owns the pace for as long as the key is held.
                if (heldKeyCode == keyCode) return true
                stopRepeating()
                if (!adjust(keyCode)) return false
                heldKeyCode = keyCode
                handler.postDelayed(repeat, INITIAL_REPEAT_DELAY_MS)
                true
            }

            KeyEvent.ACTION_UP -> {
                val consumed = heldKeyCode == keyCode
                stopRepeating()
                consumed
            }

            else -> heldKeyCode == keyCode
        }
    }

    /**
     * Moves the receiver one step. False when nothing is streaming, in which
     * case the press must reach the system so the phone behaves normally.
     */
    private fun adjust(keyCode: Int): Boolean {
        val container = (application as? AirToneApplication)?.container ?: run {
            Log.w(TAG, "volume key seen but application container unavailable")
            return false
        }
        val direction = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 1 else -1
        return container.streaming.adjustVolume(direction)
            .also { Log.d(TAG, "volume key direction=$direction taken=$it") }
    }

    private fun stopRepeating() {
        heldKeyCode = null
        handler.removeCallbacks(repeat)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = stopRepeating()

    override fun onUnbind(intent: Intent?): Boolean {
        stopRepeating()
        return super.onUnbind(intent)
    }

    private companion object {
        const val TAG = "AirTone/volumekeys"

        /**
         * Auto-repeat pacing. Every step is an RTSP round trip to the receiver,
         * so this is slower than the system's own key repeat; the full 25-step
         * range still sweeps in about three seconds.
         */
        const val INITIAL_REPEAT_DELAY_MS = 400L
        const val REPEAT_INTERVAL_MS = 150L
    }
}
