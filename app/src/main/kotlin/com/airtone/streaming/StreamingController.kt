package com.airtone.streaming

import android.content.Context
import android.content.Intent
import android.os.Build
import com.airtone.model.Receiver
import com.airtone.model.SessionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide streaming state, shared between the UI and [StreamingService].
 *
 * The chosen [Receiver] is handed over through this object rather than through
 * Intent extras: it would otherwise have to be Parcelable, which would drag
 * Android types into `:core:model` and cost that module its plain-JVM unit
 * tests. Service and UI are in the same process, so a shared reference is both
 * simpler and safer than serialising it.
 */
class StreamingController(private val context: Context) {

    private val _state = MutableStateFlow<SessionState>(SessionState.Idle)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    /**
     * Receiver volume as a 0-100 level, or null when nothing is streaming.
     *
     * Held here rather than in [SessionState] so a slider drag does not churn
     * the whole session state and everything observing it.
     */
    private val _volumeLevel = MutableStateFlow<Int?>(null)
    val volumeLevel: StateFlow<Int?> = _volumeLevel.asStateFlow()

    /** Requests a receiver volume change, from the in-app slider. */
    fun setVolume(level: Int) {
        val clamped = level.coerceIn(0, 100)
        _volumeLevel.value = clamped
        context.startService(
            Intent(context, StreamingService::class.java).apply {
                action = StreamingService.ACTION_SET_VOLUME
                putExtra(StreamingService.EXTRA_VOLUME_LEVEL, clamped)
            },
        )
    }

    /**
     * Installed by [StreamingService] for as long as a remote volume session
     * exists, and null the rest of the time.
     */
    @Volatile
    internal var volumeKeyAdjust: ((Int) -> Unit)? = null

    /**
     * Moves the receiver by one volume-key step, direction -1 or +1.
     *
     * Goes through the media session rather than [setVolume] so a key pressed
     * anywhere behaves identically to one the media-button route delivered:
     * same step size, and the system's own volume panel appears.
     *
     * Returns false when there is nothing to control, which lets a key filter
     * pass the press through to the system untouched.
     */
    fun adjustVolume(direction: Int): Boolean {
        val adjust = volumeKeyAdjust ?: return false
        adjust(direction)
        return true
    }

    /** Reports a level the service already applied, e.g. from a volume key. */
    internal fun reportVolume(level: Int?) {
        _volumeLevel.value = level
    }

    /** Set by the UI immediately before starting the service. */
    @Volatile
    var pendingReceiver: Receiver? = null
        private set

    fun start(receiver: Receiver, projectionResultCode: Int, projectionData: Intent) {
        pendingReceiver = receiver
        _state.value = SessionState.Connecting(receiver)

        val intent = Intent(context, StreamingService::class.java).apply {
            action = StreamingService.ACTION_START
            putExtra(StreamingService.EXTRA_RESULT_CODE, projectionResultCode)
            putExtra(StreamingService.EXTRA_RESULT_DATA, projectionData)
        }
        context.startForegroundService(intent)
    }

    fun stop() {
        context.startService(
            Intent(context, StreamingService::class.java).apply {
                action = StreamingService.ACTION_STOP
            },
        )
    }

    /** Clears a failure so the list stops showing it. */
    fun dismissError() {
        if (_state.value is SessionState.Failed) _state.value = SessionState.Idle
    }

    internal fun update(state: SessionState) {
        _state.value = state
        if (state !is SessionState.Streaming && state !is SessionState.Connecting) {
            _volumeLevel.value = null
        }
    }

    companion object {
        /** Android 14+ requires a fresh projection consent for every session. */
        val requiresConsentPerSession: Boolean = Build.VERSION.SDK_INT >= 34
    }
}
