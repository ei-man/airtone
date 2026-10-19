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
 * Everything the service knows about one receiver in the session. Free of
 * Android imports, so the frame accounting is testable on the JVM.
 */
class ReceiverLink(receiver: Receiver, volumeLevel: Int) {

    /** The mDNS service name, stable across a re-resolve, unlike the address. */
    val id: String = receiver.id

    /** Replaced when a reconnect re-resolves this receiver to a new address. */
    @Volatile
    var receiver: Receiver = receiver

    /**
     * Null between a link failure and its reconnect. Kept after [release], as
     * the stats screen still shows its counters.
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

    /**
     * Last level applied, 0-100; see [submitVolume]. Until the handshake, the
     * one it opens at: the link is published while connecting, and the
     * published level is stored as the speaker's.
     */
    @Volatile
    var volumeLevel: Int = volumeLevel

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

    /** The group clock when this link left the fan-out; null while attached. */
    @Volatile
    var detachedAtGroupTimestamp: Int? = null

    /** Audio this receiver missed, in frames. Accumulated by [noteRejoined]. */
    @Volatile
    var framesDropped: Long = 0L

    /** Set under the service monitor when taken out of the session. */
    @Volatile
    var closed: Boolean = false

    /** True while this receiver is, or is meant to be, playing. */
    val isAlive: Boolean get() = stage !is ReceiverStatus.Stage.Failed

    /**
     * One volume write at a time. **Per link:** a wedged receiver holds its
     * `rtspLock` for a full read timeout, and a shared worker would freeze every
     * other speaker's volume behind it.
     */
    private val volumeWorker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "airtone-volume-${id.takeLast(THREAD_NAME_TAIL)}").apply { isDaemon = true }
    }

    private val pendingVolume = AtomicInteger(NO_VOLUME)

    /** A level asked for while no session was up; see [adoptVolume]. */
    private val levelWhileConnecting = AtomicInteger(NO_VOLUME)

    /**
     * A failure reported before adoption, acted on at adoption: sessions report
     * once, so dropping it would leave the link streaming on a dead session.
     */
    @Volatile
    var failureBeforeAdoption: Pair<ReceiverSession, Throwable>? = null

    /**
     * Sends a level to this receiver; the newest request wins.
     *
     * Each write is a blocking round trip, and a held key or dragged slider
     * outpaces it, so one worker keeps them ordered and skips to the latest.
     * [volumeLevel] updates at once, as a held key steps from it.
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
        // Rejected once the link is being released.
        runCatching {
            volumeWorker.execute {
                val next = pendingVolume.getAndSet(NO_VOLUME)
                // Read now: a reconnect may have replaced the session.
                if (next != NO_VOLUME) runCatching { session?.setVolumeLevel(next) }
            }
        }
    }

    /**
     * Takes the level [session] opened at, unless another was asked for during
     * its handshake, which would otherwise snap the slider back.
     */
    fun adoptVolume(session: ReceiverSession) {
        val wanted = levelWhileConnecting.getAndSet(NO_VOLUME)
        if (wanted == NO_VOLUME || wanted == session.volumeLevel) {
            volumeLevel = session.volumeLevel
        } else {
            submitVolume(wanted)
        }
    }

    fun noteDetached(groupTimestamp: Int) {
        detachedAtGroupTimestamp = groupTimestamp
    }

    /**
     * Adds what this receiver missed while away to [framesDropped]; nothing for
     * a fresh join. Subtracted in `Int`, then widened: the counter wraps every
     * 27 hours ([RtpClock]).
     */
    fun noteRejoined(groupTimestamp: Int) {
        val detached = detachedAtGroupTimestamp ?: return
        detachedAtGroupTimestamp = null
        val missed = RtpClock.framesBetween(detached, groupTimestamp)
        if (missed > 0) framesDropped += missed.toLong()
    }

    /**
     * Closes this link for good. **Blocks; never on the main thread:** TEARDOWN
     * waits on `rtspLock`, which a wedged keep-alive can hold for 10 s.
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
