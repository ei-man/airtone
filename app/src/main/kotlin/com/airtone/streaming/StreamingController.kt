package com.airtone.streaming

import android.content.Context
import android.content.Intent
import com.airtone.capture.CaptureSource
import com.airtone.model.AirPlayVolume
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionHealth
import com.airtone.model.SessionState
import com.airtone.model.SessionStats
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Process-wide streaming state, shared between the UI and [StreamingService].
 *
 * Starting needs the service, as only a foreground service may hold a capture
 * grant. Everything after that is a call on the [LiveSession] the service
 * installs while it runs.
 */
class StreamingController(private val context: Context) {

    /** What the service offers while a session runs. */
    interface LiveSession {
        fun add(receiver: Receiver)
        fun remove(id: String)
        fun moveTo(receiver: Receiver)
        fun changeSource(source: CaptureSource)
        fun setDlnaOffset(id: String, millis: Int)
        /** A volume-key step (-1 or +1), through the media session so it matches the media-button route. */
        fun adjustFromKey(direction: Int)
        fun stats(): SessionStats
        fun health(): SessionHealth?
    }

    /** A start waiting for the service to take it: Intent extras would drag Android types into `:core:model`. */
    internal class StartRequest(
        val receiver: Receiver,
        val resultCode: Int,
        val resultData: Intent,
        val source: CaptureSource,
    )

    private val _state = MutableStateFlow<SessionState>(SessionState.Idle)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    /**
     * 0-100 levels by [Receiver.id], for every speaker in the list, playing or
     * not. **The only place a level is written:** sliders, the group slider
     * and the volume keys all land here, and each playing speaker follows it.
     */
    private val _volumeLevels = MutableStateFlow<Map<String, Int>>(emptyMap())
    val volumeLevels: StateFlow<Map<String, Int>> = _volumeLevels.asStateFlow()

    /** Persists a level; installed by `AppContainer`, null in tests. */
    @Volatile
    internal var persistVolume: ((String, Int) -> Unit)? = null

    @Volatile
    internal var live: LiveSession? = null

    @Volatile
    private var pendingStart: StartRequest? = null

    /**
     * Fills in levels from a previous run. Absent keys only: the load is
     * asynchronous, and a slider dragged meanwhile must win.
     */
    internal fun seedVolumes(saved: Map<String, Int>) {
        _volumeLevels.value = saved + _volumeLevels.value
    }

    /**
     * The level a speaker plays at: what its slider shows, or
     * [AirPlayVolume.DEFAULT_LEVEL] for a new one. One place, so the slider and
     * the handshake can't disagree. Never read from the speaker: RAOP only
     * reports it inside a session.
     */
    internal fun levelFor(receiverId: String): Int =
        _volumeLevels.value[receiverId] ?: AirPlayVolume.DEFAULT_LEVEL

    internal fun levelOf(receiverId: String): Flow<Int> =
        _volumeLevels.map { it[receiverId] ?: AirPlayVolume.DEFAULT_LEVEL }.distinctUntilChanged()

    /** Sets one speaker's level; a playing one follows at once, any other at its handshake. */
    fun setVolume(receiverId: String, level: Int) {
        val clamped = level.coerceIn(0, 100)
        if (_volumeLevels.value[receiverId] == clamped) return
        _volumeLevels.value = _volumeLevels.value + (receiverId to clamped)
        persistVolume?.invoke(receiverId, clamped)
    }

    private val liveIds: List<String> get() = _state.value.activeReceivers.map { it.receiver.id }

    /**
     * Sets every live speaker from the group slider. [scale] moves them all by
     * the change in their mean, keeping the spread; otherwise every speaker
     * gets [level].
     */
    fun setGroupVolume(level: Int, scale: Boolean) {
        val target = level.coerceIn(0, 100)
        val live = liveIds
        if (live.isEmpty()) return
        if (!scale) {
            live.forEach { setVolume(it, target) }
            return
        }
        moveGroup(target - live.map(::levelFor).average().roundToInt())
    }

    /**
     * Moves every live speaker by [delta], as the volume keys do. Each clamps
     * at its own limit, so the balance holds everywhere except at the limits.
     */
    fun moveGroup(delta: Int) {
        if (delta == 0) return
        liveIds.forEach { setVolume(it, levelFor(it) + delta) }
    }

    /** Each speaker's offset from the mean when last flattened, to restore it. */
    private var flattenedSpread: Map<String, Int>? = null

    /**
     * Applies a group volume mode change at once: switching to one level
     * flattens the speakers now. Offsets are kept, so switching back restores
     * the spread around wherever the group slider is.
     */
    fun setGroupVolumeSpread(scale: Boolean) {
        val live = liveIds
        if (live.isEmpty()) return
        val mean = live.map(::levelFor).average().roundToInt()
        if (!scale) {
            flattenedSpread = live.associateWith { levelFor(it) - mean }
            live.forEach { setVolume(it, mean) }
        } else {
            val offsets = flattenedSpread ?: return
            live.forEach { id -> offsets[id]?.let { setVolume(id, mean + it) } }
            flattenedSpread = null
        }
    }

    /** False when nothing is playing, so a key filter can pass the press on. */
    fun adjustVolume(direction: Int): Boolean {
        val session = live ?: return false
        session.adjustFromKey(direction)
        return true
    }

    /** Moves a playing DLNA speaker's offset for listening; the setting is saved separately. */
    fun previewDlnaOffset(receiverId: String, millis: Int) {
        live?.setDlnaOffset(receiverId, millis)
    }

    /** The live session counters, polled so a closed stats screen costs nothing. */
    fun stats(): SessionStats? = live?.stats()

    fun health(): SessionHealth? = live?.health()

    /**
     * Starts a session, which needs a capture grant and so an activity. [source]
     * rides along, so a settings write can't race the consent dialog.
     */
    fun start(receiver: Receiver, projectionResultCode: Int, projectionData: Intent, source: CaptureSource) {
        pendingStart = StartRequest(receiver, projectionResultCode, projectionData, source)
        _state.value = SessionState.Active(
            receivers = listOf(ReceiverStatus(receiver, ReceiverStatus.Stage.Connecting)),
            bufferFrames = null,
            sampleRate = receiver.preferredSampleRate,
        )
        context.startForegroundService(serviceIntent(StreamingService.ACTION_START))
    }

    /** Collected by the service once. */
    internal fun takeStart(): StartRequest? = pendingStart.also { pendingStart = null }

    /** Plays to [receiver] too. False when there is no session, so the caller must [start]. */
    fun addReceiver(receiver: Receiver): Boolean {
        val session = live ?: return false
        session.add(receiver)
        return true
    }

    /** Moves the whole session to [receiver] without a consent dialog. False when nothing is live. */
    fun moveTo(receiver: Receiver): Boolean {
        val session = live ?: return false
        session.moveTo(receiver)
        return true
    }

    /** Captures [source] from now on, if a session is running; the next start reads it from settings. */
    fun changeSource(source: CaptureSource) {
        live?.changeSource(source)
    }

    /** Takes a playing or failed speaker out; the session ends with the last. */
    fun remove(receiverId: String) {
        live?.remove(receiverId)
    }

    fun stop() {
        if (live == null && _state.value !is SessionState.Active) return
        context.startService(serviceIntent(StreamingService.ACTION_STOP))
    }

    /** Clears a whole-session failure so the list stops showing it. */
    fun dismissError() {
        if (_state.value is SessionState.Failed) _state.value = SessionState.Idle
    }

    internal fun update(state: SessionState) {
        _state.value = state
    }

    private fun serviceIntent(action: String): Intent =
        Intent(context, StreamingService::class.java).setAction(action)
}
