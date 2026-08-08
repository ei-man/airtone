package com.airtone.streaming

import android.content.Context
import android.content.Intent
import android.os.Build
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionHealth
import com.airtone.model.SessionState
import com.airtone.model.SessionStats
import java.util.concurrent.ConcurrentHashMap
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
     * Receiver volume as a 0-100 level, keyed by [Receiver.id], holding an
     * entry for every receiver that has not failed.
     *
     * Held here rather than in [SessionState] so a slider drag does not churn
     * the whole session state and everything observing it.
     */
    private val _volumeLevels = MutableStateFlow<Map<String, Int>>(emptyMap())
    val volumeLevels: StateFlow<Map<String, Int>> = _volumeLevels.asStateFlow()

    /**
     * Receivers picked by the UI, waiting for the service to collect them.
     *
     * A single slot was safe while only one start could ever be in flight. It
     * is not any more: two receivers picked in the same frame would both write
     * it before either intent was delivered, and the second would win twice. A
     * map keyed by id makes each pick its own handoff, drained by [claim].
     */
    private val handoff = ConcurrentHashMap<String, Receiver>()

    /** Requests a receiver volume change, from the in-app slider. */
    fun setVolume(receiverId: String, level: Int) {
        val clamped = level.coerceIn(0, 100)
        _volumeLevels.value = _volumeLevels.value + (receiverId to clamped)
        context.startService(
            serviceIntent(StreamingService.ACTION_SET_VOLUME).apply {
                putExtra(StreamingService.EXTRA_RECEIVER_ID, receiverId)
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
     * Moves every receiver by one volume-key step, direction -1 or +1.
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

    /**
     * Reads the live session counters, or null when nothing is streaming.
     *
     * Installed by [StreamingService] for the lifetime of a session. The stats
     * view polls this rather than being pushed to on a timer, so a screen that
     * is closed or backgrounded costs nothing.
     */
    @Volatile
    var statsSource: (() -> SessionStats)? = null

    fun stats(): SessionStats? = statsSource?.invoke()

    /**
     * The last power and radio reading, sampled once every
     * [SessionHealthMonitor.INTERVAL_SECONDS] rather than on demand: reading
     * the battery counters is a binder call each, and they do not move fast
     * enough to be worth polling at the stats view's rate.
     */
    @Volatile
    var healthSource: (() -> SessionHealth?)? = null

    fun health(): SessionHealth? = healthSource?.invoke()

    /** Reports the levels the service has actually applied. */
    internal fun reportVolumes(levels: Map<String, Int>) {
        _volumeLevels.value = levels
    }

    /** Collected by the service once, when it acts on the intent for [id]. */
    internal fun claim(id: String): Receiver? = handoff.remove(id)

    /** Starts a session, which needs a capture grant and so an activity. */
    fun start(receiver: Receiver, projectionResultCode: Int, projectionData: Intent) {
        handoff[receiver.id] = receiver
        // Active from the moment it is asked for, with no depth yet: the
        // handshake has not answered, and a zero there would be indistinguishable
        // from a real reading.
        _state.value = SessionState.Active(
            receivers = listOf(
                ReceiverStatus(receiver, ReceiverStatus.Stage.Connecting, codec = null),
            ),
            bufferFrames = null,
            sampleRate = receiver.capabilities.sampleRate,
        )

        val intent = serviceIntent(StreamingService.ACTION_START).apply {
            putExtra(StreamingService.EXTRA_RECEIVER_ID, receiver.id)
            putExtra(StreamingService.EXTRA_RESULT_CODE, projectionResultCode)
            putExtra(StreamingService.EXTRA_RESULT_DATA, projectionData)
        }
        context.startForegroundService(intent)
    }

    /**
     * Adds a receiver to what is already playing, reusing the capture grant.
     *
     * Returns false when there is no session to join, in which case the caller
     * has to go through [start] and the consent flow instead. A receiver that
     * is already playing is left alone; one whose row is showing a failure is
     * replaced, which is all "Try again" needs to be.
     */
    fun addReceiver(receiver: Receiver): Boolean {
        if (!state.value.isActive) return false
        handoff[receiver.id] = receiver
        context.startService(
            serviceIntent(StreamingService.ACTION_ADD).apply {
                putExtra(StreamingService.EXTRA_RECEIVER_ID, receiver.id)
            },
        )
        return true
    }

    /**
     * Moves the whole session to one receiver, reusing the capture grant.
     *
     * Returns false when nothing is active, in which case the caller has to go
     * through [start] and the consent flow instead. The guard is `isActive` and
     * not "already streaming" deliberately: a move asked for while the first
     * receiver is still connecting is an ordinary move, and treating it as a
     * cold start would cost the user a consent dialog for nothing.
     */
    fun moveTo(receiver: Receiver): Boolean {
        if (!state.value.isActive) return false
        handoff[receiver.id] = receiver
        context.startService(
            serviceIntent(StreamingService.ACTION_SWITCH).apply {
                putExtra(StreamingService.EXTRA_RECEIVER_ID, receiver.id)
            },
        )
        return true
    }

    /**
     * Takes one receiver out of the session — whether it is playing or showing
     * a failure. Both are the same gesture with the same outcome: this receiver
     * leaves the list. The session ends when the last one does.
     */
    fun remove(receiverId: String) {
        context.startService(
            serviceIntent(StreamingService.ACTION_REMOVE).apply {
                putExtra(StreamingService.EXTRA_RECEIVER_ID, receiverId)
            },
        )
    }

    fun stop() {
        context.startService(serviceIntent(StreamingService.ACTION_STOP))
    }

    /** Clears a whole-session failure so the list stops showing it. */
    fun dismissError() {
        if (_state.value is SessionState.Failed) _state.value = SessionState.Idle
    }

    internal fun update(state: SessionState) {
        _state.value = state
        // Pruned to the *live* receivers, not the streaming ones: reconnecting
        // counts as live, so a volume row does not vanish and reappear because
        // one link blipped. A failed receiver has no volume to set.
        val live = state.activeReceivers.mapTo(HashSet()) { it.receiver.id }
        val levels = _volumeLevels.value
        if (levels.keys.any { it !in live }) {
            _volumeLevels.value = levels.filterKeys { it in live }
        }
    }

    private fun serviceIntent(action: String): Intent =
        Intent(context, StreamingService::class.java).setAction(action)

    companion object {
        /** Android 14+ requires a fresh projection consent for every session. */
        val requiresConsentPerSession: Boolean = Build.VERSION.SDK_INT >= 34
    }
}
