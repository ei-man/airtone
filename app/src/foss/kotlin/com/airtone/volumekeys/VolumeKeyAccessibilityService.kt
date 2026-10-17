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
 * Intercepts the volume keys for the receivers.
 *
 * The remote `MediaSession` handles them everywhere but one place: Android
 * sends them to the *foreground* app's session, so with the captured app on
 * screen they go to local playback. Only a key filter gets in first. Presses go
 * back through that media session (`StreamingController.adjustVolume`).
 *
 * Deliberately narrow: only volume up/down, only while streaming; no screen
 * content or events; side-loaded build only ([VolumeKeyInterception]).
 */
class VolumeKeyAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())

    /**
     * The key held down: nothing repeats at this level, so we do. Its release is
     * consumed too, so the system never sees half a press.
     */
    private var heldKeyCode: Int? = null

    private val repeat = object : Runnable {
        override fun run() {
            val keyCode = heldKeyCode ?: return
            // The session ended mid-press: stop repeating, still consume the key.
            if (!adjust(keyCode)) return
            handler.postDelayed(this, REPEAT_INTERVAL_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Also in the XML; set here in case that is ever edited.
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
                // The timer owns the pace.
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

    /** Moves the receiver one step; false when not streaming, so the press passes on. */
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

        /** Slower than the system's repeat, as each step is a round trip. */
        const val INITIAL_REPEAT_DELAY_MS = 400L
        const val REPEAT_INTERVAL_MS = 150L
    }
}
