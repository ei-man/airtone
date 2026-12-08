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
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide streaming state, shared between the UI and [StreamingService].
 *
 * Receivers are handed over here rather than in Intent extras, which would
 * make them Parcelable and drag Android types into `:core:model`.
 */
class StreamingController(private val context: Context) {

    private val _state = MutableStateFlow<SessionState>(SessionState.Idle)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    /**
     * 0-100 levels by [Receiver.id]. Apart from [SessionState] so a slider drag
     * doesn't churn it, and outliving the session, since every speaker in the
     * list has a slider.
     */
    private val _volumeLevels = MutableStateFlow<Map<String, Int>>(emptyMap())
    val volumeLevels: StateFlow<Map<String, Int>> = _volumeLevels.asStateFlow()

    /** Persists a level; installed by `AppContainer`, null in tests. */
    @Volatile
    internal var persistVolume: ((String, Int) -> Unit)? = null

    /**
     * Fills in levels from a previous run. Absent keys only: the load is
     * asynchronous, and a slider dragged meanwhile must win.
     */
    internal fun seedVolumes(saved: Map<String, Int>) {
        _volumeLevels.value = saved + _volumeLevels.value
    }

    /**
     * The level to open a session at: what the slider shows, or
     * [AirPlayVolume.DEFAULT_LEVEL] for a new speaker. One place, so the slider
     * and the handshake can't disagree. Never read from the speaker: RAOP only
     * reports it inside a session.
     */
    internal fun levelFor(receiverId: String): Int =
        _volumeLevels.value[receiverId] ?: AirPlayVolume.DEFAULT_LEVEL

    /**
     * Receivers picked by the UI, waiting for the service ([claim]). A map, as
     * two picked in one frame would overwrite a single slot.
     */
    private val handoff = ConcurrentHashMap<String, Receiver>()

    /**
     * Sets a receiver's volume from the in-app slider. For a speaker not in the
     * session it is only recorded, and applied at its handshake.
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

    /** Moves a playing DLNA speaker's offset for listening; the setting is saved separately. */
    fun previewDlnaOffset(receiverId: String, millis: Int) {
        if (_state.value.statusFor(receiverId)?.isLive != true) return
        context.startService(
            serviceIntent(StreamingService.ACTION_SET_DLNA_OFFSET).apply {
                putExtra(StreamingService.EXTRA_RECEIVER_ID, receiverId)
                putExtra(StreamingService.EXTRA_OFFSET_MILLIS, millis)
            },
        )
    }

    /**
     * Sets every live receiver from the group slider. [scale] moves them all by
     * the change in their mean, keeping the spread, as the volume keys do;
     * otherwise every speaker gets [level].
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

    /** Each receiver's offset from the mean when last flattened, to restore it. */
    private var flattenedSpread: Map<String, Int>? = null

    /**
     * Applies a group volume mode change at once: switching to one level
     * flattens the speakers now. Offsets are kept, so switching back restores
     * the spread around wherever the group slider is.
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

    /** Installed by [StreamingService] while a remote volume session exists. */
    @Volatile
    internal var volumeKeyAdjust: ((Int) -> Unit)? = null

    /**
     * Moves every receiver one volume-key step (-1 or +1), through the media
     * session so it matches the media-button route. False when there is nothing
     * to control, so a key filter can pass the press on.
     */
    fun adjustVolume(direction: Int): Boolean {
        val adjust = volumeKeyAdjust ?: return false
        adjust(direction)
        return true
    }

    /** The live session counters, polled so a closed stats screen costs nothing. */
    @Volatile
    var statsSource: (() -> SessionStats)? = null

    fun stats(): SessionStats? = statsSource?.invoke()

    /**
     * The last power and radio reading, every
     * [SessionHealthMonitor.INTERVAL_SECONDS]: each battery counter is a binder call.
     */
    @Volatile
    var healthSource: (() -> SessionHealth?)? = null

    fun health(): SessionHealth? = healthSource?.invoke()

    /** The levels the service applied; merged, as the flow covers every speaker. */
    internal fun reportVolumes(levels: Map<String, Int>) {
        val previous = _volumeLevels.value
        _volumeLevels.value = previous + levels

        // Persists changes from the volume keys and panel, which bypass
        // setVolume. Only the ones that moved: this runs on every stage change.
        levels.forEach { (id, level) ->
            if (previous[id] != level) persistVolume?.invoke(id, level)
        }
    }

    /** Collected by the service once, when it acts on the intent for [id]. */
    internal fun claim(id: String): Receiver? = handoff.remove(id)

    /**
     * Starts a session, which needs a capture grant and so an activity. [source]
     * rides in the intent, so a settings write can't race the consent dialog.
     */
    fun start(
        receiver: Receiver,
        projectionResultCode: Int,
        projectionData: Intent,
        source: CaptureSource,
    ) {
        handoff[receiver.id] = receiver
        // No depth until the handshake answers.
        _state.value = SessionState.Active(
            receivers = listOf(
                ReceiverStatus(receiver, ReceiverStatus.Stage.Connecting),
            ),
            bufferFrames = null,
            sampleRate = receiver.preferredSampleRate,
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
     * False when there is no session, so the caller must [start].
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
     * Moves the whole session to one receiver, reusing the capture grant. False
     * when nothing is active. A move while still connecting is an ordinary move,
     * not a cold start with another consent dialog.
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

    /** Captures [source] from now on, if a session is running; the next start reads it from settings. */
    fun changeSource(source: CaptureSource) {
        if (!state.value.isActive) return
        context.startService(
            serviceIntent(StreamingService.ACTION_SET_SOURCE).apply {
                putExtra(StreamingService.EXTRA_CAPTURE_PACKAGE, (source as? CaptureSource.App)?.packageName)
            },
        )
    }

    /** Takes a playing or failed receiver out; the session ends with the last. */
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
        // Levels outlive the session: every row has a slider.
    }

    private fun serviceIntent(action: String): Intent =
        Intent(context, StreamingService::class.java).setAction(action)}
