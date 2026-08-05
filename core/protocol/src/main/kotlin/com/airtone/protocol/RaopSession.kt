package com.airtone.protocol

import com.airtone.log.LogCategory
import com.airtone.log.ProtocolLog
import com.airtone.model.AirPlayVolume
import com.airtone.model.AudioCodec
import com.airtone.model.EncryptionType
import com.airtone.model.Receiver
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * One streaming session to a receiver: RTSP control plus the three UDP
 * channels RAOP uses.
 *
 * Audio is sent as it is captured, in real time. The receiver plays
 * `latencyFrames` behind the newest packet, so that gap is its buffer and
 * fills naturally at start-up without us having to burst.
 *
 * Threading: [sendFrames] is called only from the audio thread. RTSP calls can
 * also come from the UI (volume) and the keep-alive thread, so they are
 * serialised on [rtspLock]; the socket and its CSeq counter are not reentrant.
 */
class RaopSession(
    private val receiver: Receiver,
    password: String? = null,
    private val log: ProtocolLog,
    /**
     * Forces the first format tried, from the settings override. Null means
     * follow what the receiver advertises.
     */
    private val codecOverride: AudioCodec? = null,
) : Closeable {

    private val password = password
    private var client = RtspClient(receiver.host, receiver.port, password, log.sinkFor(LogCategory.RTSP))
    private val rtspLock = Any()

    private val audioSocket = DatagramSocket()
    private val controlSocket = DatagramSocket()
    private val timingSocket = DatagramSocket()

    private val address: InetAddress = InetAddress.getByName(receiver.host)

    private lateinit var encoder: PayloadEncoder
    private lateinit var serverPorts: ServerPorts

    private val ssrc = Random.nextInt()
    private var sequence = Random.nextInt(0, 0xFFFF)
    private var timestamp = Random.nextInt(0, Int.MAX_VALUE / 2)
    private var isFirstPacket = true
    private var isFirstSync = true

    /** Receiver buffer depth in frames, reported at RECORD. */
    var latencyFrames: Int = 0
        private set

    /** The format actually negotiated. */
    lateinit var codec: AudioCodec
        private set

    @Volatile private var running = false
    private var keepAliveThread: Thread? = null
    private var lastSyncNanos = 0L
    private var lastKeepAliveNanos = 0L

    private lateinit var packetBuffer: ByteArray

    /** Packets sent so far, for the statistics view. */
    @Volatile var packetsSent: Long = 0L
        private set

    /** Resend requests seen. Serviced from M3; counted now for diagnosis. */
    @Volatile var resendRequests: Long = 0L
        private set

    /** Clock queries from the receiver; zero means it never engaged. */
    @Volatile var timingRequests: Long = 0L
        private set

    @Volatile var syncsSent: Long = 0L
        private set

    /** Audio bytes on the wire, headers included. Drives the bitrate reading. */
    @Volatile var bytesSent: Long = 0L
        private set

    /**
     * Runs the full handshake and starts the auxiliary channels. Throws
     * [ReceiverBusyException], [AuthenticationException] or
     * [RaopProtocolException] on failure.
     */
    fun open() {
        val capabilities = receiver.capabilities

        // An advertised format is a candidate, not a promise: see
        // Capabilities.codecPreferenceOrder for why ALAC leads.
        //
        // An override goes to the front of the queue even if the receiver never
        // advertised it — the whole reason the override exists is that what a
        // receiver advertises and what it will actually play are different
        // questions. The remaining candidates stay as fallbacks, so a bad
        // override cannot leave the user unable to stream at all.
        val advertised = capabilities.codecPreferenceOrder
        val candidates = buildList {
            codecOverride?.let { add(it) }
            advertised.forEach { if (it != codecOverride) add(it) }
        }
        if (candidates.isEmpty()) {
            throw RaopProtocolException("Receiver offers no lossless format")
        }
        if (codecOverride != null) {
            log.log(LogCategory.RTSP, "codec override: trying $codecOverride first")
        }

        var lastError: Exception? = null
        for ((index, candidate) in candidates.withIndex()) {
            try {
                openWith(candidate)
                return
            } catch (e: ReceiverBusyException) {
                throw e // Retrying with another codec cannot help.
            } catch (e: AuthenticationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                val remaining = candidates.size - index - 1
                log.log(LogCategory.RTSP, "handshake as $candidate failed (${e.message}), $remaining format(s) left")
                abandonAttempt()
            }
        }
        throw lastError ?: RaopProtocolException("Could not negotiate a format")
    }

    private fun openWith(candidate: AudioCodec) {
        val capabilities = receiver.capabilities
        codec = candidate

        encoder = when (candidate) {
            AudioCodec.PCM -> PcmPayloadEncoder(sampleRate = capabilities.sampleRate)
            AudioCodec.ALAC -> AlacPayloadEncoder(sampleRate = capabilities.sampleRate)
            else -> throw RaopProtocolException("Refusing lossy codec $candidate")
        }
        packetBuffer = ByteArray(RaopPackets.AUDIO_HEADER_BYTES + encoder.maxPayloadBytes)
        payloadScratch = ByteArray(encoder.maxPayloadBytes)

        // Anchor the frame counter to the NTP clock rather than starting it at
        // random, so both clocks describe the same instant. Receivers can then
        // relate a packet's timestamp to wall time directly, without having to
        // rely solely on the offset carried in SYNC.
        timestamp = NtpTime.toRtpTimestamp(NtpTime.now(), capabilities.sampleRate)

        client.connect()
        client.options()

        // Receivers offering MFi-SAP reject ANNOUNCE with 403 until this runs.
        if (capabilities.encryptionTypes.any { it == EncryptionType.MFI }) {
            log.log(LogCategory.RTSP, "receiver advertises et=4, running auth-setup")
            client.authSetup()
        }

        client.announce(buildSdp())

        // The timing responder must be live *before* SETUP. Receivers probe
        // the advertised timing port as part of handling SETUP and wait for a
        // reply before answering; with nothing listening they simply never
        // respond, which looks identical to the request being ignored.
        running = true
        startTimingResponder()
        startControlListener()

        serverPorts = client.setup(controlSocket.localPort, timingSocket.localPort)
        log.log(LogCategory.RTSP, "server ports: audio=${serverPorts.audio} control=${serverPorts.control} timing=${serverPorts.timing}")

        latencyFrames = client.record(sequence, timestamp)
        log.log(LogCategory.RTSP, "negotiated $codec, latency $latencyFrames frames")

        keepAliveThread = startKeepAlive()

        // Anchor the clock before any audio, so the receiver knows when the
        // first packet is meant to play.
        sendSync()

        primeBuffer()

        // Order copied from a sender proven to work on this hardware:
        // progress first, then metadata, then volume. Receivers use progress to
        // decide there is anything to play at all, and one that never receives
        // it can accept the whole session and still stay silent.
        client.setProgress(start = timestamp, current = timestamp, end = timestamp)
        sendMetadata(title = "AirTone", artist = "System audio", album = null)

        // Adopt whatever level the receiver is already at rather than forcing
        // one: overriding it means every session starts by changing the volume
        // of someone's speakers behind their back. Only fall back to a default
        // if the receiver will not say, and keep that conservative.
        val reported = runCatching { client.getVolume() }.getOrNull()
        volumeLevel = if (reported != null) {
            AirPlayVolume.decibelsToLevel(reported)
        } else {
            client.setVolume(AirPlayVolume.levelToDecibels(DEFAULT_VOLUME_LEVEL))
            DEFAULT_VOLUME_LEVEL
        }
        log.log(LogCategory.RTSP, "initial volume level $volumeLevel (receiver reported ${reported ?: "nothing"})")
    }

    /**
     * Encodes and sends one packet worth of interleaved 16-bit frames.
     * [frames] must be [RaopPackets.FRAMES_PER_PACKET].
     */
    fun sendFrames(pcm: ShortArray, frames: Int) {
        if (!running) return

        val payloadBytes = encoder.encode(pcm, frames, payloadScratch)
        RaopPackets.writeAudioHeader(packetBuffer, sequence, timestamp, ssrc, isFirstPacket)
        System.arraycopy(payloadScratch, 0, packetBuffer, RaopPackets.AUDIO_HEADER_BYTES, payloadBytes)

        val total = RaopPackets.AUDIO_HEADER_BYTES + payloadBytes
        audioSocket.send(DatagramPacket(packetBuffer, total, address, serverPorts.audio))

        isFirstPacket = false
        sequence = (sequence + 1) and 0xFFFF
        timestamp += frames
        packetsSent++
        bytesSent += total

        val now = System.nanoTime()
        if (now - lastSyncNanos >= SYNC_INTERVAL_NANOS) sendSync()
    }

    /** Last known receiver level, 0-100. */
    @Volatile
    var volumeLevel: Int = DEFAULT_VOLUME_LEVEL
        private set

    /** Sets the receiver's volume from a 0-100 level. */
    fun setVolumeLevel(level: Int) {
        val clamped = level.coerceIn(0, 100)
        volumeLevel = clamped
        synchronized(rtspLock) {
            runCatching { client.setVolume(AirPlayVolume.levelToDecibels(clamped)) }
                .onFailure { log.log(LogCategory.RTSP, "volume change rejected: ${it.message}") }
        }
    }

    /**
     * Asks the receiver what its volume actually is, since it can be changed
     * from its own controls or another app. Returns null if it will not say.
     */
    fun readVolumeLevel(): Int? {
        val decibels = synchronized(rtspLock) {
            runCatching { client.getVolume() }.getOrNull()
        } ?: return null
        return AirPlayVolume.decibelsToLevel(decibels).also { volumeLevel = it }
    }

    fun sendMetadata(title: String?, artist: String?, album: String?) {
        if (!receiver.capabilities.metadata.text) return
        val body = DmapMetadata.encode(title, artist, album)
        synchronized(rtspLock) {
            runCatching {
                client.setParameter(
                    body = body,
                    contentType = "application/x-dmap-tagged",
                    // Unsigned on the wire; a signed Int prints "rtptime=-123…".
                    extraHeaders = mapOf("RTP-Info" to "rtptime=${timestamp.toUInt()}"),
                )
            }.onFailure { log.log(LogCategory.RTSP, "metadata rejected: ${it.message}") }
        }
    }

    /** Sends cover art. Ignored when the receiver does not advertise `md` bit 1. */
    fun sendArtwork(jpeg: ByteArray) {
        if (!receiver.capabilities.metadata.artwork || jpeg.isEmpty()) return
        synchronized(rtspLock) {
            runCatching {
                client.setParameter(
                    body = jpeg,
                    contentType = "image/jpeg",
                    extraHeaders = mapOf("RTP-Info" to "rtptime=${timestamp.toUInt()}"),
                )
            }.onFailure { log.log(LogCategory.RTSP, "artwork rejected: ${it.message}") }
        }
    }

    /**
     * Reports playback position, so the receiver can show a progress bar.
     *
     * The receiver thinks in RTP frames on *our* stream, not milliseconds of
     * the source track, so the track position is expressed as an offset around
     * the current frame counter.
     */
    fun sendProgress(positionMillis: Long, durationMillis: Long) {
        if (!receiver.capabilities.metadata.progress) return
        val rate = receiver.capabilities.sampleRate
        val elapsedFrames = (positionMillis * rate / 1000).toInt()
        val remainingFrames = if (durationMillis > positionMillis) {
            ((durationMillis - positionMillis) * rate / 1000).toInt()
        } else {
            0
        }
        synchronized(rtspLock) {
            runCatching {
                client.setProgress(
                    start = timestamp - elapsedFrames,
                    current = timestamp,
                    end = timestamp + remainingFrames,
                )
            }.onFailure { log.log(LogCategory.RTSP, "progress rejected: ${it.message}") }
        }
    }

    override fun close() {
        val wasRunning = running
        running = false
        // Wakes the keep-alive out of its sleep so it exits now rather than up
        // to one interval later. The receive loops exit when their sockets close.
        keepAliveThread?.interrupt()
        keepAliveThread = null

        // Only tear down a session that actually started; otherwise this
        // blocks for a full read timeout on an unresponsive receiver.
        if (wasRunning) synchronized(rtspLock) { runCatching { client.teardown() } }
        runCatching { client.close() }
        runCatching { audioSocket.close() }
        runCatching { controlSocket.close() }
        runCatching { timingSocket.close() }
        if (::encoder.isInitialized) runCatching { encoder.close() }
        log.log(
            LogCategory.RTP,
            "session closed: $packetsSent packets, $syncsSent syncs, " +
                "$timingRequests timing requests, $resendRequests resend requests",
        )
    }

    // -- internals -----------------------------------------------------------

    /**
     * Fills the receiver's buffer with silence before live audio starts.
     *
     * SYNC tells the receiver to play the frame from `latencyFrames` ago, but a
     * live capture has no audio that old: the first frame we can send is the
     * one being captured now. Without priming, the receiver waits for data at a
     * playback point that will never arrive and stays silent -- while still
     * reporting itself as playing and never asking for retransmission, which
     * makes the fault invisible from the sender's side.
     *
     * Sending exactly `latencyFrames` of silence up front puts real audio
     * `latencyFrames` ahead of the playback point, which is the buffer depth
     * the receiver asked for at RECORD.
     */
    private fun primeBuffer() {
        val silence = ShortArray(RaopPackets.FRAMES_PER_PACKET * receiver.capabilities.channels)
        val packets = latencyFrames / RaopPackets.FRAMES_PER_PACKET
        repeat(packets) { sendFrames(silence, RaopPackets.FRAMES_PER_PACKET) }
        log.log(LogCategory.RTP, "primed $packets silent packets ($latencyFrames frames)")
    }

    /**
     * Discards a failed handshake so the next codec starts from a clean
     * socket. No TEARDOWN is sent: the session was never established, and a
     * receiver that just ignored SETUP will ignore TEARDOWN too, costing
     * another full read timeout before the retry.
     */
    private fun abandonAttempt() {
        running = false
        runCatching { client.close() }
        if (::encoder.isInitialized) runCatching { encoder.close() }
        client = RtspClient(receiver.host, receiver.port, password, log.sinkFor(LogCategory.RTSP))
    }

    /** Scratch payload buffer; reused so the audio path never allocates. */
    private lateinit var payloadScratch: ByteArray

    private fun buildSdp(): String = buildString {
        val capabilities = receiver.capabilities
        append("v=0\r\n")
        // iTunes puts the *receiver* in o= and the *sender* in c=, which reads
        // backwards but is what receivers are built against. Captured from a
        // sender that works on this hardware; do not "correct" it.
        append("o=iTunes ${Random.nextInt(Int.MAX_VALUE)} 0 IN IP4 ${receiver.host}\r\n")
        append("s=iTunes\r\n")
        append("c=IN IP4 ${client.localAddress}\r\n")
        append("t=0 0\r\n")
        append("m=audio 0 RTP/AVP 96\r\n")
        encoder.sdpAttributes.forEach { append("a=$it\r\n") }
        // Encryption is only negotiated when the receiver offers nothing
        // better; all current target hardware advertises et=0.
        require(capabilities.preferredEncryption?.txtValue == 0) {
            "Only unencrypted RAOP is supported"
        }
    }

    private fun sendSync() {
        val packet = RaopPackets.sync(
            timestamp = timestamp,
            latencyFrames = latencyFrames,
            ntpNow = NtpTime.now(),
            isFirst = isFirstSync,
        )
        runCatching {
            controlSocket.send(
                DatagramPacket(packet, packet.size, address, serverPorts.control),
            )
        }
        isFirstSync = false
        syncsSent++
        lastSyncNanos = System.nanoTime()
    }

    /**
     * Answers the receiver's clock queries. The receiver uses the round trip
     * to estimate our clock offset, so the reply must be prompt and the
     * receive timestamp taken as close to arrival as possible.
     */
    private fun startTimingResponder() = thread(name = "raop-timing", isDaemon = true) {
        val buffer = ByteArray(RaopPackets.TIMING_BYTES)
        while (running) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                timingSocket.receive(packet)
                val receivedAt = NtpTime.now()
                if (!RaopPackets.isTimingRequest(buffer, packet.length)) continue

                // Timing requests are proof the receiver is engaged with our
                // clock. Their absence means it never accepted the stream.
                timingRequests++
                if (timingRequests <= 3) log.log(LogCategory.SYNC, "timing request #$timingRequests from ${packet.address}")

                val reply = RaopPackets.timingResponse(buffer, receivedAt, NtpTime.now())
                timingSocket.send(
                    DatagramPacket(reply, reply.size, packet.address, packet.port),
                )
            } catch (e: Exception) {
                if (running) log.log(LogCategory.SYNC, "timing responder: ${e.message}")
            }
        }
    }

    /**
     * Watches the control channel. Retransmission is implemented in a later
     * milestone; counting requests here already tells us whether packet loss
     * is behind a dropout.
     */
    private fun startControlListener() = thread(name = "raop-control", isDaemon = true) {
        val buffer = ByteArray(1024)
        while (running) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                controlSocket.receive(packet)
                if (RaopPackets.isResendRequest(buffer, packet.length)) resendRequests++
            } catch (e: Exception) {
                if (running) log.log(LogCategory.NET, "control listener: ${e.message}")
            }
        }
    }

    private fun startKeepAlive() = thread(name = "raop-keepalive", isDaemon = true) {
        while (running) {
            try {
                Thread.sleep(KEEP_ALIVE_INTERVAL_MILLIS)
            } catch (e: InterruptedException) {
                return@thread // Interrupted by close(); nothing left to do.
            }
            if (!running) break
            synchronized(rtspLock) {
                runCatching { client.keepAlive() }
                    .onFailure { log.log(LogCategory.RTSP, "keep-alive failed: ${it.message}") }
            }
            lastKeepAliveNanos = System.nanoTime()
        }
    }

    private companion object {
        val SYNC_INTERVAL_NANOS = 1_000_000_000L
        const val KEEP_ALIVE_INTERVAL_MILLIS = 10_000L

        /**
         * Used only when a receiver will not report its current level. Kept
         * conservative so a session cannot start at full volume.
         */
        const val DEFAULT_VOLUME_LEVEL = 35
    }
}
