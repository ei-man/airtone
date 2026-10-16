package com.airtone.streaming

import com.airtone.model.AudioCodec
import com.airtone.model.Receiver
import com.airtone.model.ReceiverSession
import com.airtone.model.ReceiverStatus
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
 * Deliberately free of Android imports, so the wrap-safe frame accounting,
 * which is easy to get wrong, can be tested on the JVM without a device.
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
    }
}
