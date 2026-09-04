package com.airtone.streaming

import android.content.Context
import android.content.Intent
import android.os.Build
import com.airtone.capture.CaptureSource
import com.airtone.model.AirPlayVolume
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionHealth
import com.airtone.model.SessionState
import com.airtone.model.SessionStats
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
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
     * Receiver volume as a 0-100 level, keyed by [Receiver.id].
     *
     * Held here rather than in [SessionState] so a slider drag does not churn
     * the whole session state and everything observing it.
     *
     * It outlives the session on purpose: the list shows a slider for every
     * speaker, including ones nothing is playing to, and a level that vanished
     * when a speaker left the session would take the last thing anyone knew
     * about it with it.
     */
    private val _volumeLevels = MutableStateFlow<Map<String, Int>>(emptyMap())
    val volumeLevels: StateFlow<Map<String, Int>> = _volumeLevels.asStateFlow()

    /**
     * Writes a level through to [com.airtone.settings.AirToneSettings], installed
     * by `AppContainer`. Null in tests and until the graph is built.
     */
    @Volatile
    internal var persistVolume: ((String, Int) -> Unit)? = null

    /**
     * Fills in levels from a previous run, without disturbing any the user has
     * already moved this time.
     *
     * Absent keys only, because loading the store is asynchronous and a slider
     * dragged the moment the app opens must not be overwritten by the number it
     * was showing before.
     */
    internal fun seedVolumes(saved: Map<String, Int>) {
        _volumeLevels.value = saved + _volumeLevels.value
    }

    /**
     * The level to open a session at, which is whatever the slider shows —
     * remembered from this run or a previous one, or [AirPlayVolume.DEFAULT_LEVEL]
     * for a speaker never streamed to.
     *
     * The single answer to "how loud is this speaker", resolved here so the
     * slider and the handshake cannot disagree. Deliberately not a question
     * asked of the speaker: RAOP can only report a level inside a session that
     * has already started, so the remembered one is the only answer available
     * before the handshake, and so is the only one worth having after it.
     */
    internal fun levelFor(receiverId: String): Int =
        _volumeLevels.value[receiverId] ?: AirPlayVolume.DEFAULT_LEVEL

    /**
     * Receivers picked by the UI, waiting for the service to collect them.
     *
     * A single slot was safe while only one start could ever be in flight. It
     * is not any more: two receivers picked in the same frame would both write
     * it before either intent was delivered, and the second would win twice. A
     * map keyed by id makes each pick its own handoff, drained by [claim].
     */
    private val handoff = ConcurrentHashMap<String, Receiver>()

    /**
     * Requests a receiver volume change, from the in-app slider.
     *
     * A speaker that is not in the session has no RTSP connection to write to,
     * so the level is only recorded; the session applies it as part of its
     * handshake. That is the whole of what "set the volume before you start"
     * can mean.
     */
    fun setVolume(receiverId: String, level: Int) {
        val clamped = level.coerceIn(0, 100)
        _volumeLevels.value = _volumeLevels.value + (receiverId to clamped)
        persistVolume?.invoke(receiverId, clamped)

        if (_state.value.statusFor(receiverId)?.isLive == true) {
            context.startService(
                serviceIntent(StreamingService.ACTION_SET_VOLUME).apply {
                    putExtra(StreamingService.EXTRA_RECEIVER_ID, receiverId)
                    putExtra(StreamingService.EXTRA_VOLUME_LEVEL, clamped)
                },
            )
        }
    }

    /**
     * Sets every live receiver from the group slider.
     *
     * [scale] moves them all by the delta from their current mean, so a kitchen
     * deliberately set quieter than the living room stays quieter — the same
     * arithmetic the volume keys do. Without it every speaker is written the
     * same [level], which is the only way to flatten a spread once it exists.
     * Scaling cannot do that, and clamping at 0 and 100 means it slowly loses
     * the spread anyway, so both are offered rather than one being guessed at.
     */
    fun setGroupVolume(level: Int, scale: Boolean) {
        val target = level.coerceIn(0, 100)
        val live = _state.value.activeReceivers.map { it.receiver.id }
        if (live.isEmpty()) return

        if (!scale) {
            live.forEach { id -> setVolume(id, target) }
            return
        }

        val levels = _volumeLevels.value
        val current = live.mapNotNull { levels[it] }
        if (current.isEmpty()) return
        val delta = target - current.average().roundToInt()
        if (delta == 0) return
        live.forEach { id -> levels[id]?.let { setVolume(id, it + delta) } }
    }

    /**
     * How far each receiver sat from the mean when the levels were last
     * flattened, which is what putting the spread back needs. Null whenever
     * there is no flattening to undo.
     */
    private var flattenedSpread: Map<String, Int>? = null

    /**
     * Applies a change of group volume mode to the speakers themselves.
     *
     * A mode that only took effect on the next slider move would leave the
     * spread it was chosen to remove standing, so switching to one level
     * flattens them there and then. Offsets are kept rather than levels: an
     * immediate switch back restores exactly what was there, and one made
     * after the group slider has moved puts the same spread around the new
     * level instead of dragging every speaker back to the old one.
     */
    fun setGroupVolumeSpread(scale: Boolean) {
        val live = _state.value.activeReceivers.map { it.receiver.id }
        val levels = _volumeLevels.value
        val current = live.mapNotNull { levels[it] }
        if (current.isEmpty()) return
        val mean = current.average().roundToInt()

        if (!scale) {
            flattenedSpread = live.mapNotNull { id -> levels[id]?.let { id to it - mean } }.toMap()
            live.forEach { id -> setVolume(id, mean) }
        } else {
            val offsets = flattenedSpread ?: return
            live.forEach { id -> offsets[id]?.let { setVolume(id, mean + it) } }
            flattenedSpread = null
        }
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

    /**
     * Reports the levels the service has actually applied.
     *
     * Merged rather than assigned: this map covers the live links, and the flow
     * covers every speaker the list can draw a slider for.
     */
    internal fun reportVolumes(levels: Map<String, Int>) {
        val previous = _volumeLevels.value
        _volumeLevels.value = previous + levels

        // The volume keys and the system volume panel move speakers without
        // going through setVolume, so this is where those changes are made
        // durable. Only the ones that moved: publish() runs on every stage
        // change and would otherwise rewrite the whole store each time.
        levels.forEach { (id, level) ->
            if (previous[id] != level) persistVolume?.invoke(id, level)
        }
    }

    /** Collected by the service once, when it acts on the intent for [id]. */
    internal fun claim(id: String): Receiver? = handoff.remove(id)

    /**
     * Starts a session, which needs a capture grant and so an activity.
     *
     * [source] rides in the intent rather than being read from settings by the
     * service, so a preference write racing the consent dialog cannot send a
     * different app than the one on screen when the user tapped.
     */
    fun start(
        receiver: Receiver,
        projectionResultCode: Int,
        projectionData: Intent,
        source: CaptureSource,
    ) {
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
            putExtra(
                StreamingService.EXTRA_CAPTURE_PACKAGE,
                (source as? CaptureSource.App)?.packageName,
            )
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
        // Levels are deliberately not pruned to the session any more. Every row
        // in the list carries a slider now, including the speakers nothing is
        // playing to, so the last level a speaker reported stays worth keeping
        // after it leaves — and it is the only honest thing to show when it is
        // asked to come back.
    }

    private fun serviceIntent(action: String): Intent =
        Intent(context, StreamingService::class.java).setAction(action)

    companion object {
        /** Android 14+ requires a fresh projection consent for every session. */
        val requiresConsentPerSession: Boolean = Build.VERSION.SDK_INT >= 34
    }
}
