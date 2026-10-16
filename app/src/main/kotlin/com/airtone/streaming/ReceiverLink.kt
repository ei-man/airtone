package com.airtone.streaming

import com.airtone.model.AudioCodec
import com.airtone.model.Receiver
import com.airtone.model.ReceiverSession
import com.airtone.model.ReceiverStatus
import com.airtone.protocol.ControlChannelClosedException
import com.airtone.protocol.ControlChannelSilentException
import com.airtone.protocol.RtpClock
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport

/**
 * Everything the service knows about one receiver in the session.
 *
 * This is the per-receiver state that used to be a dozen fields on
 * [StreamingService], given a name so there can be several of them. Nothing
 * here is speculative: every field below was one of those fields, and the only
 * genuinely new one is [detachedAtGroupTimestamp], which exists because "what
 * did *this* speaker miss" is a question that only arises once there is more
 * than one.
 *
 * Deliberately free of Android imports, so the two pieces of arithmetic that
 * are easy to get wrong — the flapping-link rule and the wrap-safe frame
 * accounting — can be tested on the JVM without a device.
 */
class ReceiverLink(receiver: Receiver) {

    /**
     * The mDNS service name, which is stable across a re-resolve. The link is
     * keyed by this and never by the address, which moves.
     */
    val id: String = receiver.id

    /** Replaced when a reconnect re-resolves this receiver to a new address. */
    @Volatile
    var receiver: Receiver = receiver

    /**
     * The live session, or null between a link failure and the reconnect
     * that replaces it. Kept after [release] rather than cleared: its counters
     * are the only record of what this link did, and the stats screen still
     * shows the row.
     */
    @Volatile
    var session: ReceiverSession? = null

    @Volatile
    var stage: ReceiverStatus.Stage = ReceiverStatus.Stage.Connecting

    /** The format this receiver actually accepted, reused by its reconnects. */
    @Volatile
    var negotiatedCodec: AudioCodec? = null

    /** 1 or 2 for a live RAOP session; null for DLNA or before one is up. */
    @Volatile
    var airPlayVersion: Int? = null

    /** Last level applied to this receiver, 0-100. See [submitVolume]. */
    @Volatile
    var volumeLevel: Int = 0

    /** Handshakes redone after a link failure, for this receiver alone. */
    @Volatile
    var reconnects: Int = 0

    /**
     * When the session currently attached last started carrying audio. Distinct
     * from the service's session start, which spans reconnects: this one resets
     * on every handshake, so it measures how long the newest one survived.
     */
    @Volatile
    var linkEstablishedAtNanos: Long = 0L

    /**
     * Set once this receiver has shown it goes quiet on RTSP mid-stream and
     * that reconnecting does not cure it. From then on its sessions ride out
     * control-channel silence instead of being rebuilt. See
     * [noteControlSilenceFailure].
     */
    @Volatile
    var tolerateControlSilence: Boolean = false

    /** Consecutive short-lived sessions ended by control-channel silence. */
    @Volatile
    var controlSilenceFailures: Int = 0

    @Volatile
    var reconnecting: Boolean = false

    @Volatile
    var reconnectThread: Thread? = null

    /** Cuts short the reconnect loop's current wait, if it is in one. */
    fun wakeReconnect() {
        reconnectThread?.let { LockSupport.unpark(it) }
    }

    /**
     * Where the group clock stood when this link left the fan-out, or null
     * while it is attached. Differencing it against the rejoin is the whole of
     * the per-receiver dropped-frame accounting; see [noteRejoined].
     */
    @Volatile
    var detachedAtGroupTimestamp: Int? = null

    /** Audio this receiver missed, in frames. Accumulated by [noteRejoined]. */
    @Volatile
    var framesDropped: Long = 0L

    /**
     * Set when this link is taken out of the session, under the service
     * monitor. Half of the "is this handshake still wanted" test: a link that
     * has been removed and re-added is a different object, so a late handshake
     * for the old one is refused on identity as well.
     */
    @Volatile
    var closed: Boolean = false

    /** True while this receiver is, or is meant to be, playing. */
    val isAlive: Boolean get() = stage !is ReceiverStatus.Stage.Failed

    /**
     * One RTSP volume write at a time, for this receiver alone.
     *
     * **One worker per link, not one per service.** The write is a blocking
     * round trip taken under the session's `rtspLock`, and a receiver whose
     * control channel has wedged holds that for a full ten-second read timeout.
     * A single shared worker would freeze every other speaker's volume behind
     * the one that stopped answering.
     */
    private val volumeWorker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "airtone-volume-${id.takeLast(THREAD_NAME_TAIL)}").apply { isDaemon = true }
    }

    private val pendingVolume = AtomicInteger(NO_VOLUME)

    /** A level asked for while no session was up to take it; see [adoptVolume]. */
    private val levelWhileConnecting = AtomicInteger(NO_VOLUME)

    /**
     * A failure reported by a session that was open but not yet adopted, which
     * the service had no session on this link to act on yet. Checked on
     * adoption: sessions report once, so a report dropped here is never
     * repeated, and the link would show as streaming on a dead session.
     */
    @Volatile
    var failureBeforeAdoption: Pair<ReceiverSession, Throwable>? = null

    /**
     * Sends a level to this receiver, newest request wins.
     *
     * [volumeLevel] is updated here, on the caller's thread, before anything is
     * queued. A held volume key derives its next step from it and the worker
     * collapses the backlog to the latest value without ever writing the
     * intermediates, so updating it lazily would leave the group stuck one step
     * from where it started.
     *
     * The queue exists because each change is a blocking RTSP round trip and a
     * held key or a dragged slider produces them faster than the receiver
     * answers. One worker keeps them ordered — separate threads racing for
     * `rtspLock` could apply an older level last — and collapsing the backlog
     * to the latest value stops a long press from leaving a queue of stale
     * writes to work through after the key is released.
     */
    fun submitVolume(level: Int) {
        val clamped = level.coerceIn(0, 100)
        volumeLevel = clamped
        if (closed) return
        if (session == null) {
            levelWhileConnecting.set(clamped)
            return
        }
        pendingVolume.set(clamped)
        // A rejection here means the worker is already shut down, i.e. this
        // link is on its way out and has no volume left to set.
        runCatching {
            volumeWorker.execute {
                val next = pendingVolume.getAndSet(NO_VOLUME)
                // Read at execution time, not capture time: a reconnect in
                // between replaces the session, and the level belongs to
                // whichever one is live now.
                if (next != NO_VOLUME) runCatching { session?.setVolumeLevel(next) }
            }
        }
    }

    /**
     * Takes the level [session] opened at, unless another was asked for during
     * its handshake: it opened at the level current when the handshake began,
     * and adopting that would undo the change and snap the slider back.
     * Call once [session] is this link's.
     */
    fun adoptVolume(session: ReceiverSession) {
        val wanted = levelWhileConnecting.getAndSet(NO_VOLUME)
        if (wanted == NO_VOLUME || wanted == session.volumeLevel) {
            volumeLevel = session.volumeLevel
        } else {
            submitVolume(wanted)
        }
    }

    /** Records where the group clock stood as this link left the fan-out. */
    fun noteDetached(groupTimestamp: Int) {
        detachedAtGroupTimestamp = groupTimestamp
    }

    /**
     * Adds what this receiver missed while it was away to [framesDropped].
     *
     * The subtraction happens in `Int` and is widened afterwards, never the
     * reverse: the group counter wraps every 27 hours, and widening the
     * operands first would turn a few seconds of outage across the boundary
     * into four billion frames. See [RtpClock].
     *
     * A no-op for a receiver that never detached, which is what a fresh join
     * is: it did not lose the audio that played before it arrived.
     */
    fun noteRejoined(groupTimestamp: Int) {
        val detached = detachedAtGroupTimestamp ?: return
        detachedAtGroupTimestamp = null
        val missed = RtpClock.framesBetween(detached, groupTimestamp)
        if (missed > 0) framesDropped += missed.toLong()
    }

    /**
     * Decides whether reconnecting to this receiver is worth doing again.
     *
     * A receiver that stops answering RTSP, or hangs it up, shortly after every
     * handshake is not one a fresh handshake fixes — the new session wedges on the same
     * schedule, and each attempt costs a real gap in the audio. Once that
     * pattern has repeated, stop treating silence as fatal and simply keep
     * streaming; the audio was never what failed.
     *
     * Requires the pattern twice rather than once, so a receiver that really
     * did reboot still gets the reconnect that recovers it.
     *
     * @return true when this call is the one that flipped it, so the caller can
     *   say so in the log exactly once.
     */
    @Synchronized
    fun noteControlSilenceFailure(cause: Throwable): Boolean {
        val controlChannelLost = cause is ControlChannelSilentException ||
            cause is ControlChannelClosedException
        if (!controlChannelLost || tolerateControlSilence) return false
        val survivedMillis = (System.nanoTime() - linkEstablishedAtNanos) / 1_000_000
        if (survivedMillis > FLAPPING_LINK_MILLIS) {
            controlSilenceFailures = 0
            return false
        }
        controlSilenceFailures++
        if (controlSilenceFailures < CONTROL_SILENCE_FAILURES_BEFORE_TOLERATING) return false

        // Only the sessions built after this point can act on it; the one that
        // just failed has already given up. That costs this one reconnect and
        // no more.
        tolerateControlSilence = true
        return true
    }

    /**
     * Closes this link down for good.
     *
     * **Blocking, and never to be called on the main thread.** `close()` sends
     * TEARDOWN under `rtspLock`, which a wedged keep-alive can hold for a full
     * ten-second read, so a handful of wedged receivers released inline would
     * be tens of seconds of ANR.
     */
    fun release() {
        closed = true
        reconnecting = false
        wakeReconnect()
        reconnectThread = null
        volumeWorker.shutdownNow()
        pendingVolume.set(NO_VOLUME)
        session?.let { runCatching { it.close() } }
    }

    private companion object {
        /** "Nothing queued" — outside the 0-100 level range. */
        const val NO_VOLUME = -1

        /** Enough of the service name to tell two threads apart in a trace. */
        const val THREAD_NAME_TAIL = 8

        /**
         * A link that dies inside this was never really established. Sessions
         * killed by control-channel silence reach it at roughly two minutes —
         * the silence timeout plus the handshake — so the bar sits well clear
         * of that while staying far short of any real listening session.
         */
        const val FLAPPING_LINK_MILLIS = 300_000L

        /**
         * How many short-lived sessions in a row must end in silence before the
         * receiver is taken at its word. Two, so a speaker that genuinely
         * rebooted still gets the one reconnect that brings it back.
         */
        const val CONTROL_SILENCE_FAILURES_BEFORE_TOLERATING = 2
    }
}
