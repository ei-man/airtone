package com.airtone.dlna

import com.airtone.log.LogCategory
import com.airtone.log.ProtocolLog
import com.airtone.model.AirPlayVolume
import com.airtone.model.AudioSink
import com.airtone.model.BufferDepth
import com.airtone.model.DlnaEndpoint
import com.airtone.model.Receiver
import com.airtone.model.ReceiverSession
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * One renderer playing the group's audio over HTTP.
 *
 * A DLNA renderer has no clock to share and no packet timestamps, so it is
 * kept in step with the AirPlay receivers by construction instead: it is told
 * to fetch a live WAV stream, and the stream begins with exactly as much
 * silence as the group's buffer depth. Everything after that silence is the
 * live audio in real time, so the renderer plays each frame the depth after
 * it was captured -- the same instant an AirPlay receiver plays it.
 *
 * What remains is the renderer's own output latency, which the protocol does
 * not expose; [offsetMillis] trims the silence to compensate for a renderer
 * that is measured playing late (negative) or early (positive). A renderer
 * that insists on buffering more than the depth before it starts will play
 * that much late whatever the trim says, and only a deeper [BufferDepth]
 * moves it.
 *
 * Audio arrives on the audio thread and is handed over through a ring buffer
 * to the fetch's own thread, which is where the blocking socket writes
 * happen. A renderer that stops reading is noticed when the ring fills; one
 * that closes the stream and does not come back is noticed by the watchdog.
 */
class DlnaSession(
    val receiver: Receiver,
    private val server: LiveWavServer,
    override val sampleRate: Int,
    private val log: ProtocolLog,
    private val bufferDepth: BufferDepth = BufferDepth.AUTOMATIC,
    /** Trim on the leading silence, so a renderer with its own latency can be pulled into line. */
    private val offsetMillis: Int = 0,
    private val onLinkFailure: (Throwable) -> Unit = {},
) : ReceiverSession {

    private val endpoint: DlnaEndpoint =
        requireNotNull(receiver.dlna) { "${receiver.displayName} has no renderer" }
    private val soap = SoapClient(log.sinkFor(LogCategory.UPNP))
    private val transport = AvTransport(soap, endpoint.avTransportUrl)
    private val rendering = endpoint.renderingControlUrl?.let { RenderingControl(soap, it) }

    override var targetLatencyFrames: Int = 0
        private set

    @Volatile override var nextTimestamp: Int = 0
        private set

    /** Frames of silence ahead of the audio on every fetch: the depth plus the trim. */
    var primeFrames: Int = 0
        private set

    lateinit var streamUrl: String
        private set

    private val ring = ByteArray(RING_SECONDS * sampleRate * BYTES_PER_FRAME)
    private val ringLock = Object()
    private var writePos = 0L
    private var readPos = 0L
    private var fetchSerial = 0
    private var activeFetch = 0
    private var activeConnection: StreamConnection? = null
    private val firstFetch = CountDownLatch(1)

    @Volatile private var running = false
    @Volatile private var fetchLostAtNanos = 0L
    @Volatile private var linkFailureReported = false
    private var watchdog: Thread? = null
    private var token: String? = null

    @Volatile override var packetsSent: Long = 0L
        private set

    @Volatile override var bytesSent: Long = 0L
        private set

    /** Times the renderer has opened the stream; a Sonos does so three times to start. */
    @Volatile var fetches: Int = 0
        private set

    @Volatile override var volumeLevel: Int = AirPlayVolume.DEFAULT_LEVEL
        private set

    /**
     * Hands the renderer its URL and waits for it to come and fetch it. The
     * group's depth is taken as given when joining; a first session sets it
     * from the setting, aligned to whole packets so later AirPlay joiners can
     * prime to it exactly.
     */
    fun open(groupTimestamp: Int? = null, groupLatencyFrames: Int? = null, initialVolumeLevel: Int) {
        check(!running) { "already open" }
        targetLatencyFrames = groupLatencyFrames
            ?: bufferDepth.framesFor(sampleRate, null).let { it - it % AudioSink.FRAMES_PER_PACKET }
        nextTimestamp = groupTimestamp ?: (System.currentTimeMillis() * sampleRate / 1000).toInt()
        primeFrames = maxOf(0, targetLatencyFrames + (offsetMillis.toLong() * sampleRate / 1000).toInt())

        val token = Random.nextLong().toULong().toString(16)
        this.token = token
        streamUrl = server.urlFor(localAddressTowards(endpoint), token)
        server.register(token, ::serve)
        running = true
        var told = false
        try {
            transport.setUri(streamUrl, Didl.audioItem("AirTone", streamUrl))
            setVolumeLevel(initialVolumeLevel)
            transport.play()
            told = true
            log.log(LogCategory.UPNP, "${receiver.displayName}: told to play $streamUrl")
            if (!firstFetch.await(FIRST_FETCH_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                throw IOException("${receiver.displayName} did not fetch the stream")
            }
        } catch (e: Exception) {
            running = false
            server.unregister(token)
            if (told) runCatching { transport.stop() }
            throw e
        }
        watchdog = thread(name = "dlna-watchdog", isDaemon = true) { watch() }
        log.log(
            LogCategory.UPNP,
            "${receiver.displayName}: holding $targetLatencyFrames frames " +
                "(${targetLatencyFrames * 1000L / sampleRate} ms, ${bufferDepth.label}), " +
                "trim $offsetMillis ms, priming $primeFrames frames per fetch",
        )
    }

    /**
     * The silence that makes the buffer is written per fetch on the fetch's
     * own thread, so there is nothing to send here: the counter just adopts
     * the group's.
     */
    override fun primeTo(target: Int) {
        nextTimestamp = target
    }

    override fun sendFrames(pcm: ShortArray, frames: Int, rtpTimestamp: Int) {
        if (!running) return
        val bytes = frames * BYTES_PER_FRAME
        synchronized(ringLock) {
            nextTimestamp = rtpTimestamp + frames
            if (writePos - readPos + bytes > ring.size) {
                // Only a renderer that has stopped reading lets this much back
                // up; it is either paused, or gone with the socket still open.
                if (activeFetch != 0) {
                    reportLinkFailure(IOException("${receiver.displayName} stopped reading the stream"))
                }
                return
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
        packetsSent++
        bytesSent += bytes
    }

    override fun setVolumeLevel(level: Int) {
        val clamped = level.coerceIn(0, 100)
        volumeLevel = clamped
        val control = rendering ?: return
        runCatching { control.setVolume(clamped) }
            .onFailure { log.log(LogCategory.UPNP, "${receiver.displayName}: volume change rejected: ${it.message}") }
    }

    override fun close() {
        val wasRunning = running
        running = false
        watchdog?.interrupt()
        watchdog = null
        val fetch: StreamConnection?
        synchronized(ringLock) {
            fetch = activeConnection
            activeConnection = null
            activeFetch = 0
            ringLock.notifyAll()
        }
        fetch?.close()
        token?.let(server::unregister)
        if (wasRunning) {
            runCatching { transport.stop() }
                .onFailure { log.log(LogCategory.UPNP, "${receiver.displayName}: stop rejected: ${it.message}") }
        }
    }

    /**
     * Serves one fetch. Every fetch starts the timeline over: whatever is in
     * the ring is dropped, the silence is written, and the first live packet
     * follows it -- padded by however long it took to arrive, so that packet
     * still plays exactly the depth after it was captured.
     *
     * A new fetch takes over from the one before it. A Sonos opens the stream
     * three times before it settles, and each must see the same beginning.
     */
    private fun serve(connection: StreamConnection) {
        val serial: Int
        val superseded: StreamConnection?
        synchronized(ringLock) {
            serial = ++fetchSerial
            activeFetch = serial
            superseded = activeConnection
            activeConnection = connection
            readPos = writePos
            fetches++
            ringLock.notifyAll()
        }
        superseded?.close()
        fetchLostAtNanos = 0L
        val fetchedAtNanos = System.nanoTime()
        val range = connection.headers["range"]?.let { ", range $it" }.orEmpty()
        log.log(LogCategory.HTTP, "${receiver.displayName} fetched the stream (#$serial$range)")
        firstFetch.countDown()

        val out = connection.output
        val chunk = ByteArray(CHUNK_BYTES)
        try {
            out.write(WavHeader.live(sampleRate, CHANNELS))
            writeSilence(out, chunk, primeFrames.toLong() * BYTES_PER_FRAME)
            var first = true
            while (true) {
                val count: Int
                synchronized(ringLock) {
                    while (running && activeFetch == serial && readPos == writePos) ringLock.wait()
                    if (!running || activeFetch != serial) return
                    count = minOf(chunk.size.toLong(), writePos - readPos).toInt()
                    val start = (readPos % ring.size).toInt()
                    val head = minOf(count, ring.size - start)
                    System.arraycopy(ring, start, chunk, 0, head)
                    if (head < count) System.arraycopy(ring, 0, chunk, head, count - head)
                    readPos += count
                }
                if (first) {
                    first = false
                    val waitedFrames = (System.nanoTime() - fetchedAtNanos) / 1_000_000_000.0 * sampleRate
                    val padding = ByteArray(waitedFrames.toLong().toInt() * BYTES_PER_FRAME)
                    out.write(padding)
                    log.log(
                        LogCategory.HTTP,
                        "${receiver.displayName}: audio begins ${padding.size / BYTES_PER_FRAME * 1000L / sampleRate} ms " +
                            "after the fetch (#$serial)",
                    )
                }
                out.write(chunk, 0, count)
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
            if (lost && running) {
                log.log(LogCategory.HTTP, "${receiver.displayName} closed the stream (#$serial): ${e.message}")
            }
        } catch (e: InterruptedException) {
            return
        }
    }

    private fun writeSilence(out: java.io.OutputStream, zeros: ByteArray, bytes: Long) {
        var remaining = bytes
        while (remaining > 0 && running) {
            val count = minOf(remaining, zeros.size.toLong()).toInt()
            out.write(zeros, 0, count)
            remaining -= count
        }
    }

    /** A renderer that closed the stream gets a moment to open it again, as a Sonos does, before the link counts as lost. */
    private fun watch() {
        while (running) {
            try {
                Thread.sleep(WATCH_INTERVAL_MILLIS)
            } catch (e: InterruptedException) {
                return
            }
            val lostAt = fetchLostAtNanos
            if (lostAt != 0L && System.nanoTime() - lostAt > FETCH_GRACE_MILLIS * 1_000_000L) {
                reportLinkFailure(IOException("${receiver.displayName} stopped fetching the stream"))
                return
            }
        }
    }

    private fun reportLinkFailure(cause: Throwable) {
        if (linkFailureReported || !running) return
        linkFailureReported = true
        log.log(LogCategory.NET, "link to ${receiver.displayName} lost: ${cause.message}")
        // Off-thread for the same reason as RaopSession: this can be reached
        // from the audio thread, and the handler reconnects.
        thread(name = "dlna-link-failure", isDaemon = true) { onLinkFailure(cause) }
    }

    /** The address the renderer can reach this phone at, i.e. the one it would be routed from. */
    private fun localAddressTowards(endpoint: DlnaEndpoint): String {
        val host = URI(endpoint.avTransportUrl).host ?: throw IOException("bad control URL ${endpoint.avTransportUrl}")
        DatagramSocket().use { socket ->
            socket.connect(InetAddress.getByName(host), endpoint.port)
            return socket.localAddress.hostAddress?.takeIf { !socket.localAddress.isAnyLocalAddress }
                ?: throw IOException("no route to $host")
        }
    }

    companion object {
        const val CHANNELS = 2
        const val BYTES_PER_FRAME = CHANNELS * 2

        /**
         * Deeper than the deepest [BufferDepth]: a renderer that only buffers
         * a little takes the leading silence in instalments, and the ring is
         * what holds the audio arriving behind it meanwhile.
         */
        const val RING_SECONDS = 8

        const val CHUNK_BYTES = 16 * 1024
        const val FIRST_FETCH_TIMEOUT_MILLIS = 10_000L
        const val FETCH_GRACE_MILLIS = 5_000L
        const val WATCH_INTERVAL_MILLIS = 500L
    }
}
