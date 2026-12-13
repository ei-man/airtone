package com.airtone.streaming

import com.airtone.audio.SinkGroup
import com.airtone.dlna.DlnaSession
import com.airtone.model.Receiver
import com.airtone.model.ReceiverHungUpException
import com.airtone.model.ReceiverSession
import com.airtone.model.ReceiverStatus
import com.airtone.model.ReceiverStatus.Stage
import com.airtone.model.ReconnectWindow
import com.airtone.model.RtpClock
import com.airtone.model.SessionState
import com.airtone.protocol.AuthenticationException
import com.airtone.protocol.ReceiverBusyException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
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
    private val levelOf: (Receiver) -> Flow<Int>,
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

    private val sourceName = MutableStateFlow<String?>(null)

    private val _members = MutableStateFlow<List<Member>>(emptyList())
    val members: StateFlow<List<Member>> = _members.asStateFlow()

    /** Bumped when a network comes up; cuts every reconnect's backoff short. */
    private val networkUp = MutableStateFlow(0)

    val sampleRate: Int get() = group.sampleRate
    val latencyFrames: Int get() = group.latencyFrames

    // -- commands, from any thread -------------------------------------------

    /** Plays to [receiver] too. A failed one is retried in its place; a live one is left alone. */
    fun add(receiver: Receiver) = onSerial { addNow(memberReceiver(receiver)) }

    /** Replace one transport, retaining its slot and waiting for the old Stop before opening. */
    fun switchProtocol(target: Receiver, result: (Boolean) -> Unit) = onSerial {
        val current = speakers[target.id] ?: return@onSerial
        if (current.playing == null || !target.isSupported || !target.canStreamAt(sampleRate)) {
            result(false)
            return@onSerial
        }
        if (current.receiver.protocol == target.protocol) return@onSerial
        current.job.cancel()
        startSpeaker(target, Switch(current.receiver, result))
    }

    private class Switch(val fallback: Receiver, val result: (Boolean) -> Unit)

    fun remove(id: String, ifFailed: Stage.Failed? = null) = onSerial {
        if (ifFailed != null && speakers[id]?.stage !== ifFailed) return@onSerial
        speakers.remove(id)?.job?.cancel()
        publish()
        endIfNoneAlive()
    }

    /** Plays to [receiver] alone. Adds first: removing first would end the session. */
    fun moveTo(receiver: Receiver) = onSerial {
        val target = memberReceiver(receiver)
        if (!target.canStreamAt(group.sampleRate)) return@onSerial
        addNow(target)
        speakers.keys.filter { it != target.id }.forEach { id -> speakers.remove(id)?.job?.cancel() }
        publish()
        endIfNoneAlive()
    }

    /** The Wi-Fi went away or the phone's address changed: every link is gone. */
    fun networkLost(reason: String) = onSerial {
        val cause = IllegalStateException(reason)
        speakers.values.forEach { it.playing?.lost?.complete(cause) }
    }

    fun networkAvailable() {
        networkUp.value++
    }

    /** What the speakers show as playing. Each is a request to the receiver. */
    fun setSourceName(name: String) {
        sourceName.value = name
    }

    /** Not saved: a reconnect goes back to the setting. */
    fun setDlnaOffset(id: String, millis: Int) = onSerial {
        (speakers[id]?.playing?.session as? DlnaSession)?.offsetMillis = millis
    }

    /** Keeps active cards, notifications and volume labels in sync when the user renames a speaker. */
    fun updateNicknames(nicknames: Map<String, String>) = onSerial {
        var changed = false
        speakers.values.forEach { speaker ->
            val updated = speaker.receiver.withNickname(speaker.receiver.savedValue(nicknames)?.ifBlank { null })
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

        data object Connecting : State {
            override val stage = Stage.Connecting
        }

        class Playing(
            val session: ReceiverSession,
            val lost: CompletableDeferred<Throwable>,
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
        val playing: State.Playing? get() = state.value as? State.Playing

        fun member() = Member(receiver, stage, playing?.session, reconnects, framesMissed)
    }

    private fun memberReceiver(candidate: Receiver): Receiver =
        speakers.values.firstOrNull { it.receiver.sameSpeakerAs(candidate) }
            ?.let { ReceiverStatus(it.receiver, it.stage).forSelection(candidate) } ?: candidate

    private fun addNow(receiver: Receiver) {
        val existing = speakers[receiver.id]
        if (existing != null && existing.stage !is Stage.Failed) return

        startSpeaker(receiver)
    }

    private fun startSpeaker(receiver: Receiver, switch: Switch? = null) {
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
        speaker.job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ensureActive()
            SpeakerHandoff.awaitPrevious(receiver, coroutineContext.job)
            ensureActive()
            val volume = launch { speaker.applyVolumes() }
            val metadata = launch {
                speaker.follow(sourceName) { name -> if (name != null) setSourceName(name) }
            }
            try {
                speaker.live(switch)
            } finally {
                volume.cancel()
                metadata.cancel()
                speaker.playing?.session?.let { activeSession ->
                    speaker.state.value = State.Connecting
                    leaveAndClose(activeSession)
                }
            }
        }
        publish()
    }

    private suspend fun Speaker.live(switch: Switch?) {
        val initial = try {
            handshake(receiver)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (switch == null) {
                fail(explain(receiver, e))
            } else {
                log("Could not switch ${receiver.displayName} to ${receiver.protocol}: $e")
                switch.result(false)
                receiver = switch.fallback.withNickname(receiver.nickname)
                publish()
                live(null)
            }
            return
        }
        switch?.result?.invoke(true)
        monitor(initial)
    }

    private suspend fun Speaker.monitor(initial: State.Playing) {
        var active = initial
        while (true) {
            val cause = active.lost.await()
            if (cause is ReceiverHungUpException) {
                val failure = explain(receiver, cause)
                // Publish immediately so UI cards leave Streaming before socket teardown finishes.
                state.value = State.Failed(failure)
                publish()
                try {
                    leaveAndClose(active.session)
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
            active = recover(active.session, reconnecting.givesUpAt, window) ?: return
        }
    }

    /** Publish expiry even when a blocking handshake is still unwinding on IO. */
    private suspend fun Speaker.recover(
        dead: ReceiverSession,
        deadline: Long?,
        window: ReconnectWindow,
    ): State.Playing? = coroutineScope {
        val retry = async(start = CoroutineStart.UNDISPATCHED) {
            val leftAt = leaveAndClose(dead)
            reconnect(deadline, leftAt)
        }
        val link = if (deadline == null) retry.await() else withTimeoutOrNull(deadline - now()) { retry.await() }
        if (link != null) return@coroutineScope link
        // A successful join may already have published while the timeout was dispatched.
        playing?.let { return@coroutineScope it }
        retry.cancel()
        if (stage !is Stage.Failed) {
            fail(
                Stage.Failed(
                    "Lost the connection to ${receiver.displayName}.",
                    "gave up after ${window.label.lowercase()}",
                ),
            )
        }
        null
    }

    private suspend fun Speaker.reconnect(givesUpAt: Long?, leftAt: Int): State.Playing? {
        var backoff = BACKOFF_START_MILLIS
        var attempt = 0
        while (true) {
            val remaining = givesUpAt?.let { it - now() }
            if (remaining != null && remaining <= 0) return null
            attempt++
            val seen = networkUp.value
            try {
                val resolved = resolve(receiver)
                return handshake(receiver.refreshedFrom(resolved), leftAt, givesUpAt).also {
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
    private suspend fun Speaker.handshake(
        target: Receiver,
        leftAt: Int? = null,
        deadline: Long? = null,
    ): State.Playing {
        val lost = CompletableDeferred<Throwable>()
        val handshake = Handshake(
            groupTimestamp = group::timestamp,
            groupLatencyFrames = group.latencyFrames,
            volumeLevel = levelOf(target).first(),
            onLinkLost = { lost.complete(it) },
        )
        var acquired: ReceiverSession? = null
        val joinedAt = try {
            withContext(Dispatchers.IO) {
                val session = open(target, handshake)
                acquired = session
                ensureActive()
                check(deadline == null || now() < deadline) { "reconnect window expired" }
                group.join(session)
            }
        } catch (e: Throwable) {
            acquired?.let { leaveAndClose(it) }
            throw e
        }
        val fresh = checkNotNull(acquired)
        receiver = target.withNickname(receiver.nickname)
        if (stage is Stage.Reconnecting) reconnects++
        if (leftAt != null) {
            val missed = RtpClock.framesBetween(leftAt, joinedAt)
            if (missed > 0) framesMissed += missed
        }
        val joined = State.Playing(fresh, lost)
        state.value = joined
        publish()
        return joined
    }

    private suspend fun Speaker.applyVolumes() = follow(levelOf(receiver)) { level ->
        if (volumeLevel != level) setVolumeLevel(level)
    }

    /** Serialize writes per speaker and property. Slow requests skip intermediate values. */
    private suspend fun <T> Speaker.follow(values: Flow<T>, send: ReceiverSession.(T) -> Unit) {
        val sessions = state.map { (it as? State.Playing)?.session }.distinctUntilChanged()
        combine(values, sessions) { value, session -> value to session }
            .conflate()
            .collect { (value, session) ->
                if (session != null) withContext(Dispatchers.IO) { runCatching { session.send(value) } }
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
        withContext(NonCancellable + Dispatchers.IO) { runCatching { session.close() } }
        return leftAt
    }

    private val closer = CoroutineScope(Dispatchers.IO)

    private companion object {
        const val BACKOFF_START_MILLIS = 250L
        const val BACKOFF_MAX_MILLIS = 8_000L
    }
}

/**
 * A new group can start while its predecessor is still sending Stop. Keep every
 * unfinished job visible, even if an intermediate retry is itself cancelled.
 */
private object SpeakerHandoff {
    private val owners = mutableMapOf<Job, Receiver>()

    suspend fun awaitPrevious(receiver: Receiver, job: Job) {
        val previous = synchronized(owners) {
            val matches = owners.filterValues { it.sameSpeakerAs(receiver) }.keys
            owners[job] = receiver
            matches
        }
        job.invokeOnCompletion { synchronized(owners) { owners.remove(job) } }
        for (owner in previous) owner.join()
    }
}
