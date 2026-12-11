package com.airtone.dlna

import com.airtone.log.LogCategory
import com.airtone.log.ProtocolLog
import com.airtone.model.AirPlayVolume
import com.airtone.model.DlnaEndpoint
import com.airtone.model.Receiver
import com.airtone.model.ReceiverHungUpException
import com.airtone.model.ReceiverSession
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * One renderer playing the group's audio over HTTP.
 *
 * DLNA has no shared clock, so the live WAV stream starts with exactly the
 * group's depth of silence: each frame then plays the depth after capture, as
 * on AirPlay. [offsetMillis] trims for the renderer's own output latency; a
 * renderer that buffers more than the depth plays late regardless. Moving it
 * mid-stream inserts silence (later) or skips audio (earlier), so it can be
 * tuned by ear.
 *
 * A ring buffer hands audio to the fetch's thread, which does the blocking
 * writes. The watchdog notices a renderer that stopped reading or fetching,
 * and asks it whether it is still there: one that answers chose to stop
 * (another controller, or its own stop button), a [ReceiverHungUpException].
 */
class DlnaSession(
    val receiver: Receiver,
    private val server: LiveWavServer,
    override val sampleRate: Int,
    private val log: ProtocolLog,
    /** Trim on the leading silence, for the renderer's own latency. */
    initialOffsetMillis: Int = 0,
    /**
     * Called at most once, from the watchdog, when the renderer is lost or
     * hung up; the caller reconnects only the first. Must not block.
     */
    private val onLinkFailure: (Throwable) -> Unit = {},
    /** What the renderer shows as playing: the phone's name. */
    private val title: String = "AirTone",
    /** Shown as the album: what is being captured. */
    private val album: String? = null,
    /** How long a closed stream may stay closed before the renderer counts as stopped. */
    private val fetchGraceMillis: Long = FETCH_GRACE_MILLIS,
) : ReceiverSession {

    private enum class Phase { NEW, OPENING, OPEN, CLOSED }

    private val phase = AtomicReference(Phase.NEW)
    private val isActive: Boolean
        get() = phase.get().let { it == Phase.OPENING || it == Phase.OPEN }

    private val endpoint: DlnaEndpoint =
        requireNotNull(receiver.dlna) { "${receiver.displayName} has no renderer" }
    private val soap = SoapClient(log.sinkFor(LogCategory.UPNP))
    private val transport = AvTransport(soap, endpoint.avTransportUrl)
    private val rendering = endpoint.renderingControlUrl?.let { RenderingControl(soap, it) }

    override var targetLatencyFrames: Int = 0
        private set

    @Volatile override var nextTimestamp: Int = 0
        private set

    /** Positive plays later. Read by the fetch's thread as it writes. */
    @Volatile var offsetMillis: Int = initialOffsetMillis

    /** Frames of silence ahead of the audio on a new fetch: the depth plus the trim. */
    val primeFrames: Int get() = maxOf(0, targetLatencyFrames + clampedTrimFrames())

    lateinit var streamUrl: String
        private set

    // All ring and fetch fields below are guarded by ringLock.
    private val ring = ByteArray(RING_SECONDS * sampleRate * BYTES_PER_FRAME)
    private val ringLock = Object()
    private var writePos = 0L
    private var readPos = 0L
    private var fetchSerial = 0
    private var activeFetch = 0
    private var activeConnection: StreamConnection? = null
    private var fetchedAtNanos = 0L
    private var firstAudioAtNanos = 0L
    private var fetchLostAtNanos = 0L
    /** The ring filled while a fetch was open: the renderer stopped reading. */
    private var stalled = false

    private val firstFetch = CountDownLatch(1)
    private val linkLost = AtomicBoolean()
    @Volatile private var shouldSendStop = false
    private var watchdog: Thread? = null
    private var token: String? = null

    private val audioBytesSent = AtomicLong()
    override val packetsSent: Long get() = audioBytesSent.get() / PACKET_BYTES
    override val bytesSent: Long get() = audioBytesSent.get()

    /** Times the renderer has opened the stream; some open it several times to start. */
    @Volatile var fetches: Int = 0
        private set

    @Volatile override var volumeLevel: Int = AirPlayVolume.DEFAULT_LEVEL
        private set

    /**
     * Hands the renderer its URL and waits for the fetch, holding the group's
     * depth from the group's clock.
     */
    fun open(groupTimestamp: Int, groupLatencyFrames: Int, initialVolumeLevel: Int) {
        check(phase.compareAndSet(Phase.NEW, Phase.OPENING)) { "already open" }
        targetLatencyFrames = groupLatencyFrames
        nextTimestamp = groupTimestamp

        val generatedToken = Random.nextLong().toULong().toString(16)
        token = generatedToken
        streamUrl = server.urlFor(localAddressTowards(endpoint), generatedToken)
        server.register(generatedToken, ::serve)
        try {
            transport.setUri(streamUrl, Didl.audioItem(title, streamUrl, album = album))
            setVolumeLevel(initialVolumeLevel)
            shouldSendStop = true
            transport.play()
            log.log(LogCategory.UPNP, "${receiver.displayName}: told to play $streamUrl")
            if (!firstFetch.await(FIRST_FETCH_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                throw IOException("${receiver.displayName} did not fetch the stream")
            }
            if (!phase.compareAndSet(Phase.OPENING, Phase.OPEN)) {
                throw IOException("${receiver.displayName} closed while opening")
            }
            synchronized(ringLock) {
                // If an initial SetAVTransportURI probe opened and closed before Play returned,
                // start the lost-fetch grace window from now so slow AVRs aren't dropped on arrival.
                if (activeFetch == 0 && fetchLostAtNanos != 0L) {
                    fetchLostAtNanos = System.nanoTime()
                }
            }
        } catch (e: Exception) {
            close()
            throw e
        }
        watchdog = thread(name = "dlna-watchdog", isDaemon = true) { watch() }
        log.log(
            LogCategory.UPNP,
            "${receiver.displayName}: holding $targetLatencyFrames frames " +
                "(${targetLatencyFrames * 1000L / sampleRate} ms), " +
                "trim $offsetMillis ms, priming $primeFrames frames per fetch",
        )
    }

    /** The silence is written per fetch, so this only adopts the group's counter. */
    override fun primeTo(target: Int) {
        nextTimestamp = target
    }

    override fun sendFrames(pcm: ShortArray, frames: Int, rtpTimestamp: Int) {
        if (!isActive) return
        val bytes = frames * BYTES_PER_FRAME
        synchronized(ringLock) {
            nextTimestamp = rtpTimestamp + frames
            if (writePos - readPos + bytes > ring.size) {
                // A renderer that stopped reading: paused, or gone with the socket open.
                if (activeFetch != 0) stalled = true
                return
            }
            if (activeFetch != 0 && firstAudioAtNanos == 0L) {
                firstAudioAtNanos = System.nanoTime()
            }
            var at = (writePos % ring.size).toInt()
            for (i in 0 until frames * CHANNELS) {
                val sample = pcm[i].toInt()
                ring[at] = sample.toByte()
                ring[at + 1] = (sample shr 8).toByte()
                at += 2
                if (at == ring.size) at = 0
            }
            writePos += bytes
            ringLock.notifyAll()
        }
    }

    override fun setVolumeLevel(level: Int) {
        val clamped = level.coerceIn(0, 100)
        val control = rendering
        if (control == null) {
            volumeLevel = clamped
            return
        }
        runCatching { control.setVolume(clamped) }
            // Keep volumeLevel unchanged on failure so SpeakerGroup retries on the next update.
            .onSuccess { volumeLevel = clamped }
            .onFailure { log.log(LogCategory.UPNP, "${receiver.displayName}: volume change rejected: ${it.message}") }
    }

    override fun close() {
        val was = phase.getAndSet(Phase.CLOSED)
        if (was == Phase.CLOSED) return
        firstFetch.countDown()
        val watcher = watchdog
        watchdog = null
        watcher?.interrupt()
        val fetch: StreamConnection?
        synchronized(ringLock) {
            fetch = activeConnection
            activeConnection = null
            activeFetch = 0
            ringLock.notifyAll()
        }
        fetch?.close()
        token?.let(server::unregister)
        if (shouldSendStop) {
            shouldSendStop = false
            runCatching { transport.stop() }
                .onFailure { log.log(LogCategory.UPNP, "${receiver.displayName}: stop rejected: ${it.message}") }
        }
        if (watcher != null && Thread.currentThread() != watcher) {
            watcher.join(1_000)
        }
    }

    /**
     * Serves one fetch, starting the timeline over: ring dropped, silence, then
     * live audio padded so it still plays the depth after capture. A new fetch
     * replaces the last, as some renderers open the stream several times.
     */
    private fun serve(connection: StreamConnection) {
        val rangeHeader = connection.headers["range"]
        val secondaryProbe = synchronized(ringLock) {
            activeConnection != null && startsPastZero(rangeHeader)
        }
        if (secondaryProbe) {
            // Some renderers open a second GET past the end of the WAV header while keeping the first live;
            // superseding the primary GET for a non-zero Range probe would cut off playback.
            log.log(LogCategory.HTTP, "${receiver.displayName} probed $rangeHeader while streaming; ignoring")
            return
        }
        val serial: Int
        val superseded: StreamConnection?
        synchronized(ringLock) {
            serial = ++fetchSerial
            activeFetch = serial
            superseded = activeConnection
            activeConnection = connection
            readPos = writePos
            fetchedAtNanos = System.nanoTime()
            firstAudioAtNanos = 0L
            fetchLostAtNanos = 0L
            stalled = false
            fetches++
            ringLock.notifyAll()
        }
        superseded?.close()
        val range = rangeHeader?.let { ", range $it" }.orEmpty()
        log.log(LogCategory.HTTP, "${receiver.displayName} fetched the stream (#$serial$range)")
        firstFetch.countDown()

        val out = connection.output
        val chunk = ByteArray(CHUNK_BYTES)
        val zeros = ByteArray(CHUNK_BYTES)
        try {
            out.write(WavHeader.live(sampleRate, CHANNELS))
            var trim = clampedTrimFrames()
            writeSilence(out, zeros, maxOf(0, targetLatencyFrames + trim).toLong() * BYTES_PER_FRAME)
            var first = true
            while (true) {
                val count: Int
                val wanted: Int
                var initialGapNanos = 0L
                synchronized(ringLock) {
                    while (isActive && activeFetch == serial && readPos == writePos) ringLock.wait()
                    if (!isActive || activeFetch != serial) return
                    wanted = clampedTrimFrames()
                    if (wanted < trim) {
                        val skip = minOf((trim - wanted).toLong() * BYTES_PER_FRAME, writePos - readPos)
                        readPos += skip
                        trim -= (skip / BYTES_PER_FRAME).toInt()
                    }
                    count = minOf(chunk.size.toLong(), writePos - readPos).toInt()
                    val start = (readPos % ring.size).toInt()
                    val head = minOf(count, ring.size - start)
                    System.arraycopy(ring, start, chunk, 0, head)
                    if (head < count) System.arraycopy(ring, 0, chunk, head, count - head)
                    readPos += count
                    if (first && count > 0) {
                        // Measured when audio arrived in the ring rather than after
                        // writeSilence returns, so TCP backpressure isn't double-counted.
                        val arrival = firstAudioAtNanos
                        if (arrival > fetchedAtNanos) {
                            initialGapNanos = arrival - fetchedAtNanos
                        }
                    }
                }
                if (wanted > trim) {
                    writeSilence(out, zeros, (wanted - trim).toLong() * BYTES_PER_FRAME)
                    trim = wanted
                }
                if (count == 0) continue
                if (first) {
                    first = false
                    val waitedFrames = (initialGapNanos / 1_000_000_000.0 * sampleRate).toLong()
                    if (waitedFrames > 0) {
                        writeSilence(out, zeros, waitedFrames * BYTES_PER_FRAME)
                    }
                    log.log(
                        LogCategory.HTTP,
                        "${receiver.displayName}: audio begins ${waitedFrames * 1000L / sampleRate} ms " +
                            "after the fetch (#$serial)",
                    )
                }
                out.write(chunk, 0, count)
                // Counted after the socket write so a TCP stall stops advancing sent byte/packet totals.
                audioBytesSent.addAndGet(count.toLong())
            }
        } catch (e: IOException) {
            var lost = false
            synchronized(ringLock) {
                if (activeFetch == serial) {
                    activeFetch = 0
                    activeConnection = null
                    fetchLostAtNanos = System.nanoTime()
                    lost = true
                }
            }
            if (lost && isActive) {
                log.log(LogCategory.HTTP, "${receiver.displayName} closed the stream (#$serial): ${e.message}")
            }
        } catch (e: InterruptedException) {
            return
        }
    }

    private fun trimFrames(): Int = (offsetMillis.toLong() * sampleRate / 1000).toInt()

    // Leading silence clamps at 0 frames; keeping an unclamped negative trim would skew later sync deltas.
    private fun clampedTrimFrames(): Int = maxOf(-targetLatencyFrames, trimFrames())

    private fun startsPastZero(rangeHeader: String?): Boolean {
        val value = rangeHeader?.trim() ?: return false
        val start = RANGE_START.find(value)?.groupValues?.get(1)?.toLongOrNull() ?: return false
        return start > 0L
    }

    private fun writeSilence(out: java.io.OutputStream, zeros: ByteArray, bytes: Long) {
        var remaining = bytes
        while (remaining > 0 && isActive) {
            val count = minOf(remaining, zeros.size.toLong()).toInt()
            out.write(zeros, 0, count)
            remaining -= count
        }
    }

    /** A renderer that closed the stream gets a moment to reopen it before it counts as stopped. */
    private fun watch() {
        while (phase.get() == Phase.OPEN) {
            try {
                Thread.sleep(WATCH_INTERVAL_MILLIS)
            } catch (e: InterruptedException) {
                return
            }
            val (nowStalled, lostAt) = synchronized(ringLock) { stalled to fetchLostAtNanos }
            val stopped = when {
                nowStalled -> "stopped reading the stream"
                lostAt != 0L && System.nanoTime() - lostAt > fetchGraceMillis * 1_000_000L -> "stopped fetching the stream"
                else -> continue
            }
            reportLinkFailure(whyStopped(IOException("${receiver.displayName} $stopped")))
            return
        }
    }

    /**
     * Distinguishes takeover/stop from a speaker-side Wi-Fi drop: silent or ERROR_OCCURRED /
     * still trying to play our URI reconnects; another URI or stopped clears [shouldSendStop]
     * so close() does not send Stop and cut off the new device's music.
     */
    private fun whyStopped(stopped: IOException): IOException {
        val info = runCatching { transport.transportInfo() }.getOrElse {
            shouldSendStop = false
            return stopped
        }
        val uri = runCatching { transport.currentUri() }.getOrNull()
        val stillTryingOurs = ((uri.isNullOrBlank() || uri == streamUrl) &&
            info.status.equals("ERROR_OCCURRED", ignoreCase = true)) ||
            (uri == streamUrl && info.state.uppercase() in ACTIVE_STATES)
        if (stillTryingOurs) return stopped
        shouldSendStop = false
        return ReceiverHungUpException(receiver.displayName, stopped)
    }

    private fun reportLinkFailure(cause: Throwable) {
        if (phase.get() != Phase.OPEN || !linkLost.compareAndSet(false, true)) return
        log.log(LogCategory.NET, "link to ${receiver.displayName} lost: ${cause.message}")
        onLinkFailure(cause)
    }

    /** The address the renderer can reach this phone at. */
    private fun localAddressTowards(endpoint: DlnaEndpoint): String {
        val host = runCatching { URL(endpoint.avTransportUrl).host }
            .getOrNull()
            ?.removePrefix("[")
            ?.removeSuffix("]")
            ?.takeIf { it.isNotEmpty() }
            ?: throw IOException("bad control URL ${endpoint.avTransportUrl}")
        DatagramSocket().use { socket ->
            socket.connect(InetAddress.getByName(host), endpoint.port)
            return socket.localAddress.hostAddress?.takeIf { !socket.localAddress.isAnyLocalAddress }
                ?: throw IOException("no route to $host")
        }
    }

    companion object {
        const val CHANNELS = 2
        const val BYTES_PER_FRAME = CHANNELS * 2
        private val PACKET_BYTES = com.airtone.model.AudioSink.FRAMES_PER_PACKET * BYTES_PER_FRAME

        /** Deeper than any [BufferDepth]: a slow reader takes the silence in instalments. */
        const val RING_SECONDS = 8

        const val CHUNK_BYTES = 16 * 1024
        const val FIRST_FETCH_TIMEOUT_MILLIS = 10_000L
        const val FETCH_GRACE_MILLIS = 5_000L
        const val WATCH_INTERVAL_MILLIS = 500L

        private val ACTIVE_STATES = setOf("PLAYING", "TRANSITIONING")
        private val RANGE_START = Regex("""bytes\s*=\s*(\d+)-""", RegexOption.IGNORE_CASE)
    }
}
