package com.airtone.streaming

import android.content.Context
import android.content.Intent
import android.util.Log
import com.airtone.capture.CaptureSource
import com.airtone.model.AirPlayVolume
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.model.ReceiverStatus.Stage
import com.airtone.model.SessionHealth
import com.airtone.model.SessionState
import com.airtone.model.SessionStats
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * Process-wide streaming state, shared between the UI and [StreamingService].
 *
 * Starting needs the service, as only a foreground service may hold a capture
 * grant. Everything after that is a call on the [LiveSession] the service
 * installs while it runs.
 */
class StreamingController(private val context: Context) {

    /** Commands go to the queued start until the service takes over. */
    internal sealed interface Target

    internal interface Sharing : Target {
        fun resume(receivers: List<Receiver>, source: CaptureSource): Boolean
        fun stop()
    }

    /** What the service offers while a session runs. */
    internal interface LiveSession : Target {
        fun disconnect()
        fun add(receiver: Receiver)
        fun remove(id: String, ifFailed: Stage.Failed? = null)
        fun moveTo(receiver: Receiver)
        fun switchProtocol(receiver: Receiver)
        fun changeSource(source: CaptureSource): Boolean
        fun setDlnaOffset(id: String, millis: Int)
        /** A volume-key step (-1 or +1), through the media session so it matches the media-button route. */
        fun adjustFromKey(direction: Int)
        val prolongedSilence: Boolean
        fun playClicks(): AutoCloseable
        fun stats(): SessionStats
        fun health(): SessionHealth?
        fun stop()
    }

    /** A start waiting for the service to take it: Intent extras would drag Android types into `:core:model`. */
    internal class StartRequest(
        var receivers: List<Receiver>,
        val resultCode: Int,
        val resultData: Intent,
        var source: CaptureSource,
    ) : Target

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

    @Volatile private var target: Target? = null
    private val live get() = target as? LiveSession

    internal fun attach(session: Target) {
        target = session
    }

    internal fun detach(session: Target) {
        if (target === session) target = null
    }

    /**
     * Fills in levels from a previous run. Absent keys only: the load is
     * asynchronous, and a slider dragged meanwhile must win.
     */
    internal fun seedVolumes(saved: Map<String, Int>) {
        _volumeLevels.update { current -> saved + current }
    }

    /**
     * The level a speaker plays at: what its slider shows, or
     * [AirPlayVolume.DEFAULT_LEVEL] for a new one. One place, so the slider and
     * the handshake can't disagree. Never read from the speaker: RAOP only
     * reports it inside a session.
     */
    internal fun levelFor(receiver: Receiver): Int = levelFor(receiver, _volumeLevels.value)

    internal fun levelOf(receiver: Receiver): Flow<Int> =
        _volumeLevels.map { levelFor(receiver, it) }.distinctUntilChanged()

    /** Sets one speaker's level; a playing one follows at once, any other at its handshake. */
    fun setVolume(receiverId: String, level: Int) {
        val clamped = level.coerceIn(0, 100)
        writeLevels { current ->
            if (current[receiverId] == clamped) emptyMap() else mapOf(receiverId to clamped)
        }
    }

    /**
     * Moves one speaker from its slider. Dragging a live speaker out of "Same
     * level" drops the remembered spread and returns true so the toggle flips to
     * "Keep balance".
     */
    fun setVolumeFromSlider(receiverId: String, level: Int, scaleVolume: Boolean): Boolean {
        setVolume(receiverId, level)
        val live = state.value.activeReceivers
        val brokeSameMode = !scaleVolume && live.size > 1 && live.any { it.receiver.id == receiverId }
        if (brokeSameMode) flattenedSpread = null
        return brokeSameMode
    }

    /**
     * Sets every live speaker from the group slider. [scale] moves them all by
     * the change in their mean, keeping the spread; otherwise every speaker
     * gets [level].
     */
    fun setGroupVolume(level: Int, scale: Boolean) {
        val target = level.coerceIn(0, 100)
        updateGroup { _, current, mean -> if (scale) current + (target - mean) else target }
    }

    /**
     * Moves every live speaker by [delta], as the volume keys do. Each clamps
     * at its own limit, so the balance holds everywhere except at the limits.
     */
    fun moveGroup(delta: Int) {
        if (delta == 0) return
        updateGroup { _, current, _ -> current + delta }
    }

    /** Each speaker's offset from the mean when last flattened, to restore it. */
    private var flattenedSpread: Map<String, Int>? = null

    /**
     * Applies a group volume mode change at once: switching to one level
     * flattens the speakers now. Offsets are kept, so switching back restores
     * the spread around wherever the group slider is.
     */
    fun setGroupVolumeSpread(scale: Boolean) {
        if (!scale) {
            val session = state.value
            val levels = volumeLevels.value
            val mean = groupLevel(session, levels)
            flattenedSpread = session.activeReceivers.associate { it.receiver.id to levelFor(it.receiver, levels) - mean }
            updateGroup { _, _, _ -> mean }
        } else {
            val offsets = flattenedSpread ?: return
            flattenedSpread = null
            updateGroup { id, _, mean -> offsets[id]?.plus(mean) }
        }
    }

    private inline fun updateGroup(compute: (id: String, current: Int, mean: Int) -> Int?) {
        val session = state.value
        val live = session.activeReceivers
        if (live.isEmpty()) return
        writeLevels { levels ->
            val mean = groupLevel(session, levels)
            buildMap {
                for ((receiver) in live) {
                    val level = compute(receiver.id, levelFor(receiver, levels), mean) ?: continue
                    val clamped = level.coerceIn(0, 100)
                    if (levels[receiver.id] != clamped) put(receiver.id, clamped)
                }
            }
        }
    }

    private inline fun writeLevels(changesFor: (Map<String, Int>) -> Map<String, Int>) {
        var changes: Map<String, Int> = emptyMap()
        _volumeLevels.update { current ->
            changes = changesFor(current)
            if (changes.isEmpty()) current else current + changes
        }
        changes.forEach { (id, level) -> persistVolume?.invoke(id, level) }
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

    fun playClicks(): AutoCloseable? = live?.playClicks()

    val prolongedSilence = flow {
        while (true) {
            emit(live?.prolongedSilence == true)
            delay(1_000)
        }
    }

    /**
     * Starts a session, which needs a capture grant and so an activity. [source]
     * rides along, so a settings write can't race the consent dialog.
     */
    fun start(receivers: List<Receiver>, projectionResultCode: Int, projectionData: Intent, source: CaptureSource) {
        require(receivers.isNotEmpty())
        val request = StartRequest(receivers, projectionResultCode, projectionData, source)
        flattenedSpread = null
        target = request
        publishPending(request)
        runCatching {
            context.startForegroundService(serviceIntent(StreamingService.ACTION_START))
        }.onFailure { error ->
            Log.w("AirTone", "could not start streaming service", error)
            failStart(receivers.first(), Stage.Failed("Could not start streaming.", error.toString()))
        }
    }

    /** Surfaces a launch failure (for example missing permissions or OS foreground restriction). */
    fun failStart(receiver: Receiver, failure: Stage.Failed) {
        if (target is LiveSession || target is Sharing) return
        target = null
        update(SessionState.Failed(receiver, failure))
    }

    /** Collected by the service once. */
    internal fun takeStart(): StartRequest? = (target as? StartRequest)?.also { target = null }

    internal fun resume(receivers: List<Receiver>, source: CaptureSource): Boolean =
        (target as? Sharing)?.resume(receivers, source) == true

    /** Plays to [receiver] too. False when there is no session, so the caller must [start]. */
    fun addReceiver(receiver: Receiver): Boolean {
        when (val current = target) {
            null, is Sharing -> return false
            is LiveSession -> current.add(receiver)
            is StartRequest -> if (current.receivers.none { it.sameSpeakerAs(receiver) }) {
                current.receivers += receiver
                publishPending(current)
            }
        }
        return true
    }

    fun switchProtocol(receiver: Receiver) {
        live?.switchProtocol(receiver)
    }

    /** Moves the whole session to [receiver] without a consent dialog. */
    fun moveTo(receiver: Receiver): Boolean {
        when (val current = target) {
            null, is Sharing -> return false
            is LiveSession -> current.moveTo(receiver)
            is StartRequest -> {
                current.receivers = listOf(receiver)
                publishPending(current)
            }
        }
        return true
    }

    /** Captures [source] from now on, if a session is running; the next start reads it from settings. */
    internal fun changeSource(source: CaptureSource): Boolean {
        val current = target
        if (current is LiveSession) return current.changeSource(source)
        if (source is CaptureSource.Apps && source.uidsOrNull(context) == null) return false
        if (current is StartRequest) current.source = source
        return true
    }

    /** Takes a playing or failed speaker out; the session ends with the last. */
    fun remove(receiverId: String) {
        when (val current = target) {
            null, is Sharing -> return
            is LiveSession -> current.remove(receiverId)
            is StartRequest -> {
                current.receivers = current.receivers.filterNot { it.id == receiverId }
                if (current.receivers.isEmpty()) stop() else publishPending(current)
            }
        }
    }

    fun dismissFailure(id: String, failure: Stage.Failed) {
        live?.remove(id, failure)
    }

    fun disconnect() {
        live?.disconnect() ?: stop()
    }

    fun stop() {
        flattenedSpread = null
        val session = target
        target = null
        if (_state.value is SessionState.Active || _state.value is SessionState.Sharing) {
            _state.value = SessionState.Idle
        }
        // An empty foreground start stops itself. A queued STOP could kill a replacement.
        when (session) {
            is LiveSession -> session.stop()
            is Sharing -> session.stop()
            else -> Unit
        }
    }

    /** Clears a whole-session failure so the list stops showing it. */
    fun dismissError() {
        if (_state.value is SessionState.Failed) _state.value = SessionState.Idle
    }

    internal fun update(state: SessionState) {
        // Do not let a tearing-down session clobber a queued replacement start.
        if (target is StartRequest) return
        if (!state.isActive) flattenedSpread = null
        _state.value = state
    }

    private fun publishPending(pending: StartRequest) {
        val first = pending.receivers.firstOrNull() ?: return
        _state.value = SessionState.Active(
            receivers = pending.receivers.map { ReceiverStatus(it, ReceiverStatus.Stage.Connecting) },
            bufferFrames = null,
            sampleRate = first.preferredSampleRate,
        )
    }

    private fun serviceIntent(action: String): Intent =
        Intent(context, StreamingService::class.java).setAction(action)

    companion object {
        fun levelFor(receiver: Receiver, levels: Map<String, Int>): Int =
            receiver.savedValue(levels) ?: AirPlayVolume.DEFAULT_LEVEL

        /** Mean level of live speakers, counting untouched ones at [AirPlayVolume.DEFAULT_LEVEL]. */
        fun groupLevel(session: SessionState, levels: Map<String, Int>): Int {
            val live = session.activeReceivers
            if (live.isEmpty()) return AirPlayVolume.DEFAULT_LEVEL
            return live.map { levelFor(it.receiver, levels) }.average().roundToInt()
        }
    }
}
