package com.airtone.streaming

import com.airtone.dlna.DlnaSession
import com.airtone.model.ReceiverStatus.Stage
import com.airtone.model.ReconnectWindow
import com.airtone.model.Receiver
import com.airtone.model.ReceiverHungUpException
import com.airtone.model.ReceiverSession
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionState
import com.airtone.protocol.AuthenticationException
import com.airtone.protocol.ReceiverBusyException
import com.airtone.protocol.RtpClock
import com.airtone.protocol.SinkGroup
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The speakers of one session, each living through the same lifecycle:
 *
 * ```
 * Connecting ─ok─▶ Streaming ─link lost─▶ Reconnecting ─ok─▶ Streaming
 *     │                  │                     │
 *     └─failed─▶ Failed ◀┴─hung up   window ran out, or busy
 * ```
 *
 * A speaker that hangs up ([ReceiverHungUpException]) or answers busy is let
 * go: another device took it, and reconnecting would take it back.
 *
 * One coroutine per speaker walks it, so its state is never assembled from
 * flags. Removing a speaker cancels that coroutine, which leaves the group and
 * closes its session wherever it was. All state is touched on one thread
 * ([serial]); handshakes and other blocking calls run on [Dispatchers.IO].
 *
 * Speakers join and leave [group] under a capture that never stops: since
 * Android 14 a new capture needs consent from an activity, which a background
 * service can't start.
 *
 * Plain Kotlin, no Android, so it runs against fake receivers on the JVM.
 */
class SpeakerGroup(
    private val group: SinkGroup,
    /** Opens a session to a receiver; blocks for the whole handshake. */
    private val open: (Receiver, Handshake) -> ReceiverSession,
    /** Looks a receiver up again before a reconnect: a roam or DHCP renewal can move it. */
    private val resolve: suspend (Receiver) -> Receiver,
    /** Says what went wrong in words the user can act on. */
    private val explain: (Receiver, Throwable) -> Stage.Failed,
    private val reconnectWindow: suspend () -> ReconnectWindow,
    /** Each speaker's remembered level; the only writer of volume is its owner. */
    private val levelOf: (String) -> Flow<Int>,
    /** Every speaker has stopped or failed; the session should end in this state. */
    private val onEmpty: (SessionState) -> Unit,
    private val log: (String) -> Unit,
    /** Milliseconds on the clock the UI counts [Stage.Reconnecting.givesUpAt] down on. */
    private val now: () -> Long,
) {
    /** What a session needs to open in step with the group. */
    class Handshake(
        /** Live group clock read at RECORD/FLUSH after pairing and SETUP finish. */
        val groupTimestamp: () -> Int,
        val groupLatencyFrames: Int,
        val volumeLevel: Int,
        /** Called once, from any thread, when the link is judged dead. */
        val onLinkLost: (Throwable) -> Unit,
    )

    /** One speaker as published: immutable, so readable from any thread. */
    data class Member(
        val receiver: Receiver,
        val stage: Stage,
        /** Null until connected, and between a link loss and its reconnect. */
        val session: ReceiverSession?,
        val reconnects: Int,
        /** Audio this speaker missed while reconnecting, from the group clock. */
        val framesMissed: Long,
    ) {
        val status: ReceiverStatus get() = ReceiverStatus(receiver, stage)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val serial = Dispatchers.Default.limitedParallelism(1)

    private val scope = CoroutineScope(
        SupervisorJob() + serial + CoroutineExceptionHandler { _, e -> log("speaker group: $e") },
    )

    /** In the order added, so the list on screen doesn't reshuffle when one blips. */
    private val speakers = LinkedHashMap<String, Speaker>()

    private var latestSourceName: String? = null
    private val dlnaOffsets = HashMap<String, Int>()

    private val _members = MutableStateFlow<List<Member>>(emptyList())
    val members: StateFlow<List<Member>> = _members.asStateFlow()

    /** Bumped when a network comes up; cuts every reconnect's backoff short. */
    private val networkUp = MutableStateFlow(0)

    val sampleRate: Int get() = group.sampleRate
    val latencyFrames: Int get() = group.latencyFrames

    // -- commands, from any thread -------------------------------------------

    /** Plays to [receiver] too. A failed one is retried in its place; a live one is left alone. */
    fun add(receiver: Receiver) = onSerial { addNow(memberReceiver(receiver)) }

    fun remove(id: String) = onSerial {
        speakers.remove(id)?.let(::retire)
        publish()
        endIfNoneAlive()
    }

    /** Plays to [receiver] alone. Adds first: removing first would end the session. */
    fun moveTo(receiver: Receiver) = onSerial {
        val target = memberReceiver(receiver)
        addNow(target)
        speakers.keys.filter { it != target.id }.forEach { id -> speakers.remove(id)?.let(::retire) }
        publish()
        endIfNoneAlive()
    }

    /** The Wi-Fi went away or the phone's address changed: every link is gone. */
    fun networkLost(reason: String) = onSerial {
        val cause = IllegalStateException(reason)
        speakers.values.forEach { it.lost?.complete(cause) }
    }

    fun networkAvailable() {
        networkUp.value++
    }

    /** What the speakers show as playing. Each is a request to the receiver. */
    fun setSourceName(name: String) = onSerial {
        latestSourceName = name
        speakers.values.mapNotNull { it.session }.forEach { session ->
            // Fan out concurrently: one slow renderer must not hold up the others.
            scope.launch(Dispatchers.IO) { runCatching { session.setSourceName(name) } }
        }
    }

    /** Not saved: a reconnect goes back to the setting. */
    fun setDlnaOffset(id: String, millis: Int) = onSerial {
        dlnaOffsets[id] = millis
        (speakers[id]?.session as? DlnaSession)?.offsetMillis = millis
    }

    /** Keeps active cards, notifications and volume labels in sync when the user renames a speaker. */
    fun updateNicknames(nicknames: Map<String, String>) = onSerial {
        var changed = false
        speakers.values.forEach { speaker ->
            val updated = speaker.receiver.withNickname(nicknames[speaker.receiver.id])
            if (updated != speaker.receiver) {
                speaker.receiver = updated
                changed = true
            }
        }
        if (changed) publish()
    }

    /**
     * Ends every speaker. Sessions close in the background, as TEARDOWN can
     * take seconds; [onClosed] runs once they all have.
     */
    fun close(onClosed: () -> Unit = {}) {
        val job = scope.coroutineContext.job
        job.cancel()
        closer.launch {
            job.join()
            onClosed()
        }
    }

    // -- lifecycle ------------------------------------------------------------

    private sealed interface State {
        val stage: Stage
        val session: ReceiverSession? get() = null
        val lost: CompletableDeferred<Throwable>? get() = null

        data object Connecting : State {
            override val stage = Stage.Connecting
        }

        class Playing(
            override val session: ReceiverSession,
            override val lost: CompletableDeferred<Throwable>,
        ) : State {
            override val stage = Stage.Streaming
        }

        class Reconnecting(override val stage: Stage.Reconnecting) : State

        class Failed(override val stage: Stage.Failed) : State
    }

    private inner class Speaker(var receiver: Receiver) {
        val state = MutableStateFlow<State>(State.Connecting)
        var reconnects = 0
        var framesMissed = 0L
        var job: Job = Job().apply { complete() }

        val stage: Stage get() = state.value.stage
        val session: ReceiverSession? get() = state.value.session
        val lost: CompletableDeferred<Throwable>? get() = state.value.lost

        fun member() = Member(receiver, stage, session, reconnects, framesMissed)
    }

    /**
     * Speakers taken out whose sessions may still be closing. A speaker added
     * back waits for it: its own TEARDOWN racing the new handshake would look
     * like another device holding the speaker.
     */
    private val closing = HashMap<String, Job>()

    private fun retire(speaker: Speaker) {
        speaker.job.cancel()
        val id = speaker.receiver.id
        val job = speaker.job
        closing[id] = job
        job.invokeOnCompletion { onSerial { if (closing[id] === job) closing.remove(id) } }
    }

    private fun memberReceiver(candidate: Receiver): Receiver =
        speakers.values.firstOrNull { it.receiver.sameSpeakerAs(candidate) }
            ?.receiver?.refreshedFrom(candidate) ?: candidate

    private fun addNow(receiver: Receiver) {
        val existing = speakers[receiver.id]
        if (existing != null && existing.stage !is Stage.Failed) return
        val previous = existing?.job ?: closing.remove(receiver.id)

        val speaker = Speaker(receiver)
        // Same key: a retried speaker keeps its place in the list.
        speakers[receiver.id] = speaker
        if (!receiver.canStreamAt(group.sampleRate)) {
            speaker.state.value = State.Failed(
                Stage.Failed(
                    "Cannot play at the same time as the others",
                    "receiver wants ${receiver.preferredSampleRate}Hz; the group streams at ${group.sampleRate}Hz",
                ),
            )
            log("${receiver.displayName} cannot join: ${(speaker.stage as Stage.Failed).technicalDetail}")
            publish()
            endIfNoneAlive()
            return
        }
        speaker.job = scope.launch {
            previous?.join()
            val volume = launch { speaker.applyVolumes() }
            try {
                speaker.live()
            } finally {
                volume.cancel()
                speaker.session?.let { activeSession ->
                    speaker.state.value = State.Connecting
                    withContext(NonCancellable) { leaveAndClose(activeSession) }
                }
            }
        }
        publish()
    }

    private suspend fun Speaker.live() {
        var lost = try {
            handshake(receiver)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(explain(receiver, e))
            return
        }
        while (true) {
            val cause = lost.await()
            val dead = session
            if (cause is ReceiverHungUpException) {
                val failure = explain(receiver, cause)
                // Publish immediately so UI cards leave Streaming before socket teardown finishes.
                state.value = State.Failed(failure)
                publish()
                try {
                    dead?.let { leaveAndClose(it) }
                } finally {
                    fail(failure)
                }
                return
            }
            log("reconnecting to ${receiver.displayName}: ${cause.message}")
            val window = reconnectWindow()
            val reconnecting = Stage.Reconnecting(
                attempt = reconnects + 1,
                givesUpAt = window.seconds?.let { now() + it * 1_000 },
            )
            state.value = State.Reconnecting(reconnecting)
            publish()
            val leftAt = dead?.let { leaveAndClose(it) }

            lost = reconnect(window, leftAt) ?: run {
                if (stage is Stage.Failed) return
                log("giving up on ${receiver.displayName} after ${window.label}")
                fail(
                    Stage.Failed(
                        "Lost the connection to ${receiver.displayName}.",
                        "gave up after ${window.label.lowercase()}",
                    ),
                )
                return
            }
        }
    }

    /** Retries with backoff until connected or past the window; null on giving up. */
    private suspend fun Speaker.reconnect(window: ReconnectWindow, leftAt: Int?): CompletableDeferred<Throwable>? {
        val givesUpAt = (stage as Stage.Reconnecting).givesUpAt
        var backoff = BACKOFF_START_MILLIS
        var attempt = 0
        while (true) {
            val remaining = givesUpAt?.let { it - now() }
            if (remaining != null && remaining <= 0) return null
            attempt++
            val seen = networkUp.value
            try {
                val resolved = if (remaining != null) {
                    withTimeoutOrNull(remaining) { resolve(receiver) } ?: return null
                } else {
                    resolve(receiver)
                }
                return handshake(receiver.refreshedFrom(resolved), leftAt).also {
                    log("reconnected to ${receiver.displayName} at ${receiver.host} after $attempt attempt(s)")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Retrying can't fix a password, nor take back a speaker another device took meanwhile.
                if (e is AuthenticationException || e is ReceiverBusyException || e is ReceiverHungUpException) {
                    fail(explain(receiver, e))
                    return null
                }
                val left = givesUpAt?.let { it - now() }
                if (left != null && left <= 0) return null
                val wait = left?.let { minOf(backoff, it) } ?: backoff
                log("reconnect attempt $attempt failed: ${e.message}; retrying in ${wait}ms")
                withTimeoutOrNull(wait) { networkUp.first { it != seen } }
                backoff = (backoff * 2).coerceAtMost(BACKOFF_MAX_MILLIS)
            }
        }
    }

    /**
     * Handshakes with [target] and joins the group. [leftAt]: the group clock
     * when this speaker dropped out, to count what it missed.
     */
    private suspend fun Speaker.handshake(target: Receiver, leftAt: Int? = null): CompletableDeferred<Throwable> {
        val lost = CompletableDeferred<Throwable>()
        val handshake = Handshake(
            groupTimestamp = group::timestamp,
            groupLatencyFrames = group.latencyFrames,
            volumeLevel = levelOf(target.id).first(),
            onLinkLost = { lost.complete(it) },
        )
        val (fresh, joinedAt) = blocking(cleanup = { (session, _) -> closeLater(session) }) {
            val session = open(target, handshake)
            try {
                session to group.join(session)
            } catch (e: Throwable) {
                runCatching { session.close() }
                throw e
            }
        }
        receiver = target.withNickname(receiver.nickname)
        if (stage is Stage.Reconnecting) reconnects++
        if (leftAt != null) {
            val missed = RtpClock.framesBetween(leftAt, joinedAt)
            if (missed > 0) framesMissed += missed
        }
        dlnaOffsets[target.id]?.let { (fresh as? DlnaSession)?.offsetMillis = it }
        latestSourceName?.let { name ->
            scope.launch(Dispatchers.IO) { runCatching { fresh.setSourceName(name) } }
        }
        state.value = State.Playing(fresh, lost)
        publish()
        return lost
    }

    /** Sends the remembered level whenever it or the session changes; the newest wins. */
    private suspend fun Speaker.applyVolumes() {
        combine(levelOf(receiver.id), state.map { it.session }.distinctUntilChanged()) { level, session ->
            level to session
        }
            .conflate()
            .collect { (level, session) ->
                if (session != null && session.volumeLevel != level) {
                    blocking { runCatching { session.setVolumeLevel(level) } }
                }
            }
    }

    private fun Speaker.fail(failure: Stage.Failed) {
        state.value = State.Failed(failure)
        log("${receiver.displayName} failed: ${failure.message}" + (failure.technicalDetail?.let { " ($it)" } ?: ""))
        publish()
        endIfNoneAlive()
    }

    private fun publish() {
        _members.value = speakers.values.map { it.member() }
    }

    /**
     * Ends the session once no speaker is connecting, playing or reconnecting:
     * the failure to show is the most actionable one.
     */
    private fun endIfNoneAlive() {
        if (speakers.values.any { it.stage !is Stage.Failed }) return
        val failures = speakers.values.map { it.receiver to it.stage as Stage.Failed }
        val (receiver, failure) = failures.firstOrNull { it.second.needsPassword }
            ?: failures.firstOrNull { it.second.isBusy }
            ?: failures.lastOrNull()
            ?: return onEmpty(SessionState.Idle)
        onEmpty(SessionState.Failed(receiver, failure))
    }

    // -- helpers ----------------------------------------------------------------

    private fun onSerial(block: suspend () -> Unit) {
        scope.launch { block() }
    }

    /** Out of the fan-out first: a closed session left in it takes a send error per packet. */
    private suspend fun leaveAndClose(session: ReceiverSession): Int {
        val leftAt = group.leave(session)
        blocking(cleanup = { closeLater(session) }) { runCatching { session.close() } }
        return leftAt
    }

    /** For a session whose owner was cancelled: never on [serial], as close() blocks. */
    private fun closeLater(session: ReceiverSession) {
        group.leave(session)
        closer.launch { runCatching { session.close() } }
    }

    /** Outlives [scope], so sessions still close after [close]. */
    private val closer = CoroutineScope(Dispatchers.IO)

    /**
     * Runs [block] on [Dispatchers.IO]. Blocking calls can't be interrupted, so a
     * cancel waits for it to return; what it returned then goes to [cleanup].
     */
    private suspend fun <T> blocking(cleanup: (T) -> Unit = {}, block: () -> T): T {
        val result = AtomicReference<T?>(null)
        try {
            return withContext(Dispatchers.IO) { block().also { result.set(it) } }
        } catch (e: CancellationException) {
            result.get()?.let(cleanup)
            throw e
        }
    }

    private companion object {
        const val BACKOFF_START_MILLIS = 250L
        const val BACKOFF_MAX_MILLIS = 8_000L
    }
}
