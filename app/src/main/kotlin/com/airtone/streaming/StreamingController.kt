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
    }

    companion object {
        /** Android 14+ requires a fresh projection consent for every session. */
        val requiresConsentPerSession: Boolean = Build.VERSION.SDK_INT >= 34
    }
}
