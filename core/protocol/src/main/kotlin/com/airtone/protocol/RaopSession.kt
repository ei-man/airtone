package com.airtone.protocol

import com.airtone.log.LogCategory
import com.airtone.log.ProtocolLog
import com.airtone.model.AirPlayVersion
import com.airtone.model.AirPlayVolume
import com.airtone.model.EncryptionType
import com.airtone.model.Receiver
import com.airtone.model.ReceiverHungUpException
import com.airtone.model.ReceiverSession
import com.airtone.model.ReceiverStats
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * One streaming session to a receiver, over one protocol, opened once: RTSP
 * control, then audio through an [RtpStream] built from what the handshake
 * settled. AirPlay 1 or 2 is fixed at construction; [open] in the companion
 * falls back to AirPlay 1 in a fresh session.
 *
 * Audio is sent in real time as it is captured; the receiver plays
 * `latencyFrames` behind the newest packet. The caller supplies every packet's
 * timestamp, so one counter can drive several sessions that play the same
 * frame at the same instant.
 *
 * Threading: [sendFrames] runs on the audio thread, [primeTo] on the thread
 * that opened or joined the session. RTSP calls also come from the UI and the
 * keep-alive, so they are serialised on [rtspLock].
 */
class RaopSession(
    private val receiver: Receiver,
    password: String? = null,
    private val log: ProtocolLog,
    /**
     * Called at most once, when the link is lost; the caller reconnects. Must
     * not block: it can run on the audio thread.
     */
    private val onLinkFailure: (Throwable) -> Unit = {},
    private val airPlay2: Boolean = false,
    /** What the receiver shows as playing, and as the sender: the phone's name. */
    private val senderName: String = "AirTone",
    /** Shown as the album, under [senderName]: what is being captured. */
    @Volatile private var sourceName: String? = null,
    /** Builds the payload encoder for a sample rate. A seam for JVM tests, where the native ALAC encoder cannot load. */
    private val encoderFactory: (Int) -> PayloadEncoder = { sampleRate -> AlacPayloadEncoder(sampleRate = sampleRate) },
    /** How patient to be with a quiet receiver. A seam for tests; the defaults are the real ones. */
    private val linkTimings: LinkTimings = LinkTimings(),
) : ReceiverSession {

    private enum class Phase { NEW, OPENING, OPEN, CLOSED }

    private val phase = AtomicReference(Phase.NEW)

    private val client = RtspClient(
        receiver.host, receiver.port, password, log.sinkFor(LogCategory.RTSP),
        userAgent = if (airPlay2) RtspClient.AIRPLAY2_USER_AGENT else RtspClient.USER_AGENT,
    )
    private val rtspLock = Any()
    private val resourceLock = Any()

    // Initialized lazily inside open() after TCP connect so failed/fallback attempts spend zero sockets or codecs.
    private var address: InetAddress? = null
    private var audioSocket: DatagramSocket? = null
    private var controlSocket: DatagramSocket? = null
    private var timingSocket: DatagramSocket? = null
    private var timing: TimingResponder? = null
    private var encoder: PayloadEncoder? = null
    private var scheduler: ScheduledExecutorService? = null

    private val initialSequence = Random.nextInt(0, 0xFFFF)

    /** Where the timeline starts: one depth behind the group, primed forward by [open]. */
    private var start = 0

    /** Built once the handshake has settled every parameter. */
    @Volatile private var stream: RtpStream? = null

    private var eventChannel: AirPlay2EventChannel? = null

    private val linkLost = AtomicBoolean()

    override val nextTimestamp: Int get() = stream?.nextTimestamp ?: start

    /** The rate this session streams at. Everything in a group must agree on it. */
    override val sampleRate: Int get() = receiver.capabilities.sampleRate

    /**
     * The depth the receiver reported at RECORD; usually null. Kept apart from
     * [targetLatencyFrames] so the UI never shows our default as the receiver's.
     */
    var advertisedLatencyFrames: Int? = null
        private set

    /** The depth actually held: what SYNC states and priming fills. */
    override var targetLatencyFrames: Int = 0
        private set

    val protocolVersion: Int get() = if (airPlay2) 2 else 1

    /** Why AirPlay 2 was given up for this AirPlay 1 session, or null if it was not. */
    var airPlay2FallbackReason: String? = null
        private set

    override val packetsSent: Long get() = stream?.packetsSent ?: 0L
    override val bytesSent: Long get() = stream?.bytesSent ?: 0L
    val syncsSent: Long get() = stream?.syncsSent ?: 0L
    val resendRequests: Long get() = stream?.resendRequests ?: 0L
    val packetsResent: Long get() = stream?.packetsResent ?: 0L

    /** Requests for packets already evicted: each one is an audible dropout. */
    val resendMisses: Long get() = stream?.resendMisses ?: 0L

    override fun stats(receiver: Receiver, reconnects: Int, framesDropped: Long): ReceiverStats = ReceiverStats(
        receiver = receiver,
        codec = receiver.defaultCodec,
        airPlayVersion = protocolVersion,
        packetsSent = packetsSent,
        bytesSent = bytesSent,
        syncsSent = syncsSent,
        timingRequests = timingRequests,
        resendRequests = resendRequests,
        packetsResent = packetsResent,
        resendMisses = resendMisses,
        advertisedLatencyFrames = advertisedLatencyFrames,
        reconnects = reconnects,
        framesDropped = framesDropped,
        roundTripMillis = roundTripMillis,
    )

    /** Clock queries from the receiver; zero means it never engaged. */
    val timingRequests: Long get() = timing?.requests ?: 0L

    /**
     * Round trip of the last RTSP keep-alive. TCP, not the audio path, but RAOP
     * gives the sender nothing better.
     */
    @Volatile var roundTripMillis: Double? = null
        private set

    @Volatile
    override var volumeLevel: Int = AirPlayVolume.DEFAULT_LEVEL
        private set

    /** Level changes asked for since [open], guarded by [rtspLock] so the start-up re-send cannot win a race. */
    private var volumeChanges = 0

    /** What a handshake settled. */
    private class Negotiated(
        val ports: ServerPorts,
        val seal: PayloadSeal,
        val start: Int,
        val syncTimestamp: Int,
        val advertisedLatencyFrames: Int?,
        val keepAliveIntervalMillis: Long,
        val keepAlive: RtspClient.() -> Unit,
    )

    fun open(groupTimestamp: Int, groupLatencyFrames: Int, initialVolumeLevel: Int) =
        open({ groupTimestamp }, groupLatencyFrames, initialVolumeLevel)

    /**
     * Runs the full handshake and starts streaming. Throws
     * [ReceiverBusyException], [AuthenticationException],
     * [ReceiverUnreachableException] or [RaopProtocolException] on failure, and
     * is closed by then.
     *
     * Samples [groupTimestamp] after the handshake settles so SYNC reflects current
     * time rather than seconds spent pairing/falling back, starting [groupLatencyFrames]
     * behind it and priming forward to stand where the group is.
     *
     * [initialVolumeLevel] is written during the handshake, so the speaker
     * never plays at a level nobody chose.
     */
    fun open(groupTimestamp: () -> Int, groupLatencyFrames: Int, initialVolumeLevel: Int) {
        check(phase.compareAndSet(Phase.NEW, Phase.OPENING)) { "a session opens once" }
        try {
            require(groupLatencyFrames % RaopPackets.FRAMES_PER_PACKET == 0) {
                "group depth $groupLatencyFrames is not a whole number of packets"
            }
            targetLatencyFrames = groupLatencyFrames

            val negotiated = if (airPlay2) handshakeAirPlay2(groupTimestamp) else handshakeAirPlay1(groupTimestamp)
            advertisedLatencyFrames = negotiated.advertisedLatencyFrames
            logNegotiated(negotiated.seal)

            val rtpStream = synchronized(resourceLock) {
                checkOpenPhase()
                RtpStream(
                    address = checkNotNull(address),
                    ports = negotiated.ports,
                    audioSocket = checkNotNull(audioSocket),
                    controlSocket = checkNotNull(controlSocket),
                    encoder = checkNotNull(encoder),
                    seal = negotiated.seal,
                    resendCarriesSequence = airPlay2,
                    latencyFrames = targetLatencyFrames,
                    sequence = initialSequence,
                    firstTimestamp = negotiated.start,
                    log = log,
                ).also { stream = it }
            }

            // Before any audio, and for where priming ends, so it agrees with
            // every later SYNC. A failed send here fails the handshake.
            rtpStream.sync(negotiated.syncTimestamp)
            rtpStream.primeTo(negotiated.syncTimestamp)
            sendInitialParameters(initialVolumeLevel)

            synchronized(resourceLock) {
                if (!phase.compareAndSet(Phase.OPENING, Phase.OPEN)) {
                    throw IOException("${receiver.displayName}: closed while opening")
                }
                scheduler = Executors.newSingleThreadScheduledExecutor { task ->
                    Thread(task, "raop-keepalive").apply { isDaemon = true }
                }
            }
            watchLink(negotiated.keepAliveIntervalMillis, negotiated.keepAlive)
            if (airPlay2) reassertVolumeAfterStartUp()
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private fun checkOpenPhase() {
        if (phase.get() != Phase.OPENING) {
            throw IOException("${receiver.displayName}: closed while opening")
        }
    }

    private fun ensureSockets() {
        val resolved = try {
            InetAddress.getByName(receiver.host)
        } catch (e: IOException) {
            throw ReceiverUnreachableException(receiver.displayName, e)
        }
        synchronized(resourceLock) {
            checkOpenPhase()
            address = resolved
            audioSocket = DatagramSocket()
            controlSocket = DatagramSocket()
            val tSock = DatagramSocket().also { timingSocket = it }
            // Live before SETUP: receivers query our clock while handling it, and never answer if nothing replies.
            timing = TimingResponder(tSock, resolved, log)
        }
    }

    private fun ensureEncoder(): PayloadEncoder {
        val built = encoderFactory(receiver.capabilities.sampleRate)
        return synchronized(resourceLock) {
            if (phase.get() != Phase.OPENING) {
                runCatching { built.close() }
                throw IOException("${receiver.displayName}: closed while opening")
            }
            encoder = built
            built
        }
    }

    private fun handshakeAirPlay1(groupTimestamp: () -> Int): Negotiated {
        val capabilities = receiver.capabilities
        if (!capabilities.offersAlac) throw RaopProtocolException("Receiver does not offer ALAC")

        // Always stereo, whatever `ch` says: an advertised value is a candidate,
        // not a promise, and refusing on a TXT key would lock out hardware that
        // plays stereo fine. Logged, so a mono receiver that misbehaves points here.
        if (capabilities.channels != 2) {
            log.log(LogCategory.RTSP, "${receiver.displayName} advertises ch=${capabilities.channels}; sending stereo anyway")
        }
        val seal = if (capabilities.preferredEncryption == EncryptionType.RSA) PayloadSeal.RsaAes(RaopAes()) else PayloadSeal.Clear

        connect()
        ensureSockets()
        val payloadEncoder = ensureEncoder()
        client.options()

        // Receivers offering MFi-SAP reject ANNOUNCE with 403 until this runs.
        if (capabilities.encryptionTypes.any { it == EncryptionType.MFI }) {
            log.log(LogCategory.RTSP, "receiver advertises et=4, running auth-setup")
            client.authSetup()
        }

        client.announce(sdp(seal, payloadEncoder))
        val ports = client.setup(checkNotNull(controlSocket).localPort, checkNotNull(timingSocket).localPort)
        log.log(LogCategory.RTSP, "server ports: audio=${ports.audio} control=${ports.control} timing=${ports.timing}")

        // Sample after SETUP so the clock isn't stale by handshake latency.
        val targetTimestamp = groupTimestamp()
        val recordStart = RtpClock.joinStart(targetTimestamp, targetLatencyFrames)
        start = recordStart
        // Recorded for the UI even for a joiner, whose depth is the group's.
        val advertised = client.record(initialSequence, recordStart)
        return Negotiated(ports, seal, recordStart, targetTimestamp, advertised, linkTimings.keepAliveIntervalMillis) {
            keepAlive()
        }
    }

    /**
     * AirPlay 2 with transient pairing and NTP timing, ALAC only.
     *
     * Modelled on pyatv's sender. ALAC because `/info` commonly lists only ALAC
     * and AAC-LC, and PCM then stalls stream SETUP. NTP because PTP needs UDP
     * 319/320, which an app can't bind.
     */
    private fun handshakeAirPlay2(groupTimestamp: () -> Int): Negotiated {
        if (sampleRate != AIRPLAY2_SAMPLE_RATE) {
            throw RaopProtocolException("AirPlay 2 is only spoken at $AIRPLAY2_SAMPLE_RATE Hz")
        }
        connect()
        client.addressSessionBySender = true

        val info = client.info()
        @Suppress("UNCHECKED_CAST")
        val streamFormats = ((info["supportedAudioFormatsExtended"] as? Map<String, Any?>)?.get("audioStream") as? List<*>)
            ?.mapNotNull { (it as? Number)?.toInt() }
        if (streamFormats != null && ALAC_44100_16_2 !in streamFormats) {
            throw RaopProtocolException("receiver streams no ALAC over AirPlay 2 (formats $streamFormats)")
        }

        val secret = client.pairTransient(log.sinkFor(LogCategory.RTSP))
        client.enableEncryption(
            writeKey = Hkdf.sha512(secret, "Control-Salt", "Control-Write-Encryption-Key"),
            readKey = Hkdf.sha512(secret, "Control-Salt", "Control-Read-Encryption-Key"),
        )

        ensureSockets()
        ensureEncoder()

        val deviceId = randomDeviceId()
        val base = client.setupPlist(
            mapOf(
                "deviceID" to deviceId,
                "sessionUUID" to UUID.randomUUID().toString().uppercase(),
                "timingPort" to checkNotNull(timingSocket).localPort,
                "timingProtocol" to "NTP",
                "isMultiSelectAirPlay" to true,
                "groupContainsGroupLeader" to false,
                "macAddress" to deviceId,
                // pyatv's identity, which receivers accept.
                "model" to "iPhone14,3",
                "name" to senderName,
                "osBuildVersion" to "20F66",
                "osName" to "iPhone OS",
                "osVersion" to "16.5",
                "senderSupportsRelay" to false,
                "sourceVersion" to "690.7.1",
                "statsCollectionEnabled" to false,
            ),
        )
        val receiverTimingPort = (base["timingPort"] as? Number)?.toInt() ?: 0
        (base["eventPort"] as? Number)?.toInt()?.takeIf { it > 0 }?.let { port ->
            val channel = AirPlay2EventChannel(receiver.host, port, secret, log.sinkFor(LogCategory.RTSP))
            synchronized(resourceLock) {
                if (phase.get() != Phase.OPENING) {
                    channel.close()
                    throw IOException("${receiver.displayName}: closed while opening")
                }
                eventChannel = channel
            }
        }

        val streamKey = ByteArray(ChaCha20Poly1305.KEY_BYTES).also { SecureRandom().nextBytes(it) }
        val reply = client.setupPlist(
            mapOf(
                "streams" to listOf(
                    mapOf(
                        "audioFormat" to ALAC_44100_16_2_MASK,
                        "audioMode" to "default",
                        "controlPort" to checkNotNull(controlSocket).localPort,
                        "ct" to COMPRESSION_ALAC,
                        "isMedia" to true,
                        "latencyMax" to maxOf(88200, targetLatencyFrames),
                        "latencyMin" to 11025,
                        "shk" to streamKey,
                        "spf" to RaopPackets.FRAMES_PER_PACKET,
                        "sr" to sampleRate,
                        "type" to STREAM_TYPE_REALTIME,
                        "supportsDynamicStreamID" to false,
                        "streamConnectionID" to (Random.nextLong() and Long.MAX_VALUE),
                    ),
                ),
            ),
        )
        @Suppress("UNCHECKED_CAST")
        val stream = (reply["streams"] as? List<Map<String, Any?>>)?.firstOrNull()
            ?: throw RaopProtocolException("stream SETUP returned no stream")
        val dataPort = (stream["dataPort"] as? Number)?.toInt()
            ?: throw RaopProtocolException("stream SETUP returned no dataPort")
        val controlPort = (stream["controlPort"] as? Number)?.toInt() ?: dataPort
        log.log(LogCategory.RTSP, "AirPlay 2 server ports: audio=$dataPort control=$controlPort timing=$receiverTimingPort")

        val advertised = client.recordAirPlay2()
        // Sample after pairing and SETUP so the clock isn't seconds behind wall time.
        val targetTimestamp = groupTimestamp()
        val flushStart = RtpClock.joinStart(targetTimestamp, targetLatencyFrames)
        start = flushStart
        client.flush(initialSequence, flushStart)
        // The receiver keeps this channel open and expects /feedback on it.
        return Negotiated(
            ServerPorts(audio = dataPort, control = controlPort, timing = receiverTimingPort),
            PayloadSeal.ChaCha(streamKey),
            flushStart,
            targetTimestamp,
            advertised,
            FEEDBACK_INTERVAL_MILLIS,
        ) { feedback() }
    }

    private fun connect() {
        try {
            client.connect(readTimeoutMillis = linkTimings.rtspReadTimeoutMillis)
        } catch (e: IOException) {
            // A link fault, so falling back to AirPlay 1 cannot help.
            throw ReceiverUnreachableException(receiver.displayName, e)
        }
    }

    private fun logNegotiated(seal: PayloadSeal) {
        val rate = sampleRate
        log.log(
            LogCategory.RTSP,
            "negotiated ALAC over AirPlay $protocolVersion${seal.description}, receiver advertises " +
                (advertisedLatencyFrames?.let { "$it frames (${it * 1000 / rate} ms)" } ?: "no latency") +
                "; holding $targetLatencyFrames frames (${targetLatencyFrames * 1000 / rate} ms)",
        )
    }

    private fun sendInitialParameters(initialVolumeLevel: Int) {
        // Progress, metadata, volume, as working senders do. A receiver that
        // never gets progress can accept the session and stay silent.
        client.setProgress(start = nextTimestamp, current = nextTimestamp, end = nextTimestamp)
        // An empty artist, or a receiver keeps the last sender's.
        sendMetadata(title = senderName, artist = "", album = sourceName.orEmpty())

        // Written, never read back: the app owns the level, and shows it before
        // any session exists.
        volumeLevel = initialVolumeLevel.coerceIn(0, 100)
        client.setVolume(AirPlayVolume.levelToDecibels(volumeLevel))
        log.log(LogCategory.RTSP, "initial volume level $volumeLevel")
    }

    /**
     * A receiver woken by AirPlay 2 can apply its stored level after ours, so
     * send it again once settled, unless the user has moved it since.
     */
    private fun reassertVolumeAfterStartUp() {
        scheduler?.schedule({
            synchronized(rtspLock) {
                if (volumeChanges == 0 && phase.get() == Phase.OPEN) {
                    val level = volumeLevel
                    runCatching { client.setVolume(AirPlayVolume.levelToDecibels(level)) }
                        .onFailure { log.log(LogCategory.RTSP, "volume reassert rejected: ${it.message}") }
                    log.log(LogCategory.RTSP, "volume level $level sent again after start-up")
                }
            }
        }, VOLUME_REASSERT_DELAY_MILLIS, TimeUnit.MILLISECONDS)
    }

    /** Encodes and sends one packet stamped [rtpTimestamp]; [frames] is [RaopPackets.FRAMES_PER_PACKET]. */
    override fun sendFrames(pcm: ShortArray, frames: Int, rtpTimestamp: Int) {
        val stream = stream ?: return
        try {
            stream.send(pcm, frames, rtpTimestamp)
        } catch (e: IOException) {
            // UDP fails silently, so a throw means the route is gone: reconnect.
            reportLinkLost(e)
        }
    }

    /** Sends silence until [nextTimestamp] reaches [target]. Blocks for the burst, so never on the audio thread. */
    override fun primeTo(target: Int) {
        val s = stream ?: return
        if (s.primeTo(target) > 0) {
            // Keep the receiver's NTP-to-RTP anchor aligned with nextTimestamp after catch-up padding.
            s.sync()
        }
    }

    override fun setSourceName(name: String) {
        sourceName = name
        if (phase.get() == Phase.OPEN) sendMetadata(title = senderName, artist = "", album = name)
    }

    override fun setVolumeLevel(level: Int) {
        val clamped = level.coerceIn(0, 100)
        synchronized(rtspLock) {
            volumeChanges++
            runCatching { client.setVolume(AirPlayVolume.levelToDecibels(clamped)) }
                .onSuccess { volumeLevel = clamped }
                .onFailure { log.log(LogCategory.RTSP, "volume change rejected: ${it.message}") }
        }
    }

    /**
     * The phone and the source, sent at the handshake and when the source
     * changes. No real track information: reading it needs notification access,
     * not worth asking for.
     */
    private fun sendMetadata(title: String?, artist: String?, album: String?) {
        if (!receiver.capabilities.metadata.text) return
        val body = DmapMetadata.encode(title, artist, album)
        synchronized(rtspLock) {
            runCatching {
                client.setParameter(
                    body = body,
                    contentType = "application/x-dmap-tagged",
                    // Unsigned on the wire; a signed Int prints "rtptime=-123…".
                    extraHeaders = mapOf("RTP-Info" to "rtptime=${nextTimestamp.toUInt()}"),
                )
            }.onFailure { log.log(LogCategory.RTSP, "metadata rejected: ${it.message}") }
        }
    }

    override fun close() {
        val was = phase.getAndSet(Phase.CLOSED)
        if (was == Phase.CLOSED) return
        val activeScheduler: ScheduledExecutorService?
        val activeStream: RtpStream?
        val activeEvent: AirPlay2EventChannel?
        val audioSock: DatagramSocket?
        val controlSock: DatagramSocket?
        val timingSock: DatagramSocket?
        val payloadEncoder: PayloadEncoder?
        synchronized(resourceLock) {
            activeScheduler = scheduler; scheduler = null
            activeStream = stream; stream = null
            activeEvent = eventChannel; eventChannel = null
            audioSock = audioSocket; audioSocket = null
            controlSock = controlSocket; controlSocket = null
            timingSock = timingSocket; timingSocket = null
            payloadEncoder = encoder; encoder = null
        }
        activeScheduler?.shutdownNow()
        // Takes the send lock, so no packet is mid-encode once it returns.
        activeStream?.stop()

        // Only once open: a failed handshake has nothing to tear down, and on a
        // dead link it would wait a full read timeout.
        if (was == Phase.OPEN) synchronized(rtspLock) { runCatching { client.teardown() } }
        runCatching { client.close() }
        activeEvent?.close()
        // Closing the sockets ends the resend and timing threads.
        audioSock?.let { runCatching { it.close() } }
        controlSock?.let { runCatching { it.close() } }
        timingSock?.let { runCatching { it.close() } }
        payloadEncoder?.let { runCatching { it.close() } }
        log.log(
            LogCategory.RTP,
            "session closed: ${activeStream?.packetsSent ?: 0L} packets, ${activeStream?.syncsSent ?: 0L} syncs, " +
                "$timingRequests timing requests, ${activeStream?.resendRequests ?: 0L} resend requests " +
                "(${activeStream?.packetsResent ?: 0L} packets resent, ${activeStream?.resendMisses ?: 0L} too old)",
        )
    }

    private fun sdp(seal: PayloadSeal, payloadEncoder: PayloadEncoder): String = buildString {
        append("v=0\r\n")
        // Receiver in o=, sender in c=, as iTunes does. Backwards, but expected.
        append("o=iTunes ${Random.nextInt(Int.MAX_VALUE)} 0 ${formatSdpAddress(receiver.host)}\r\n")
        append("s=iTunes\r\n")
        append("c=${formatSdpAddress(client.localAddress)}\r\n")
        append("t=0 0\r\n")
        append("m=audio 0 RTP/AVP 96\r\n")
        payloadEncoder.sdpAttributes.forEach { append("a=$it\r\n") }
        (seal as? PayloadSeal.RsaAes)?.sdpAttributes?.forEach { append("a=$it\r\n") }
    }

    /**
     * Keeps the RTSP session alive, and watches the link. One missed reply is
     * routine on Wi-Fi; [KEEP_ALIVE_FAILURES_BEFORE_LOST] in a row is a lost
     * link, and the caller reconnects, which also restores volume. The
     * receiver closing the connection or answering 453 is a [ReceiverHungUpException]:
     * that is how shairport-sync and Sonos drop a sender another device took over.
     */
    private fun watchLink(intervalMillis: Long, probe: RtspClient.() -> Unit) {
        var consecutiveFailures = 0
        scheduler?.scheduleWithFixedDelay({
            if (linkLost.get()) return@scheduleWithFixedDelay
            val startNanos = System.nanoTime()
            synchronized(rtspLock) { runCatching { client.probe() } }
                .onSuccess {
                    roundTripMillis = (System.nanoTime() - startNanos) / 1_000_000.0
                    consecutiveFailures = 0
                }.onFailure { error ->
                    consecutiveFailures++
                    log.log(LogCategory.RTSP, "keep-alive failed ($consecutiveFailures): ${error.message}")
                    when {
                        client.closedByReceiver || error is ReceiverBusyException ->
                            reportLinkLost(ReceiverHungUpException(receiver.displayName, error))
                        consecutiveFailures >= KEEP_ALIVE_FAILURES_BEFORE_LOST ->
                            reportLinkLost(ControlChannelSilentException(receiver.displayName))
                    }
                }
        }, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS)
    }

    private fun reportLinkLost(cause: Throwable) {
        if (phase.get() != Phase.OPEN || !linkLost.compareAndSet(false, true)) return
        log.log(LogCategory.NET, "link to ${receiver.displayName} lost: ${cause.message}")
        onLinkFailure(cause)
    }

    companion object {
        /**
         * Opens a session over AirPlay 2 where [version] and the receiver allow,
         * else AirPlay 1. Under [AirPlayVersion.AUTOMATIC] an AirPlay 2
         * handshake the receiver turns down is thrown away whole and AirPlay 1
         * tried in a fresh session; most likely the receiver insists on PTP
         * timing, which needs ports 319/320 an app cannot bind.
         *
         * @param session builds an unopened session; true for AirPlay 2.
         */
        fun open(
            receiver: Receiver,
            version: AirPlayVersion,
            groupTimestamp: Int,
            groupLatencyFrames: Int,
            initialVolumeLevel: Int,
            log: ProtocolLog,
            session: (airPlay2: Boolean) -> RaopSession,
        ): RaopSession = open(
            receiver, version, { groupTimestamp }, groupLatencyFrames, initialVolumeLevel, log, session,
        )

        fun open(
            receiver: Receiver,
            version: AirPlayVersion,
            groupTimestamp: () -> Int,
            groupLatencyFrames: Int,
            initialVolumeLevel: Int,
            log: ProtocolLog,
            session: (airPlay2: Boolean) -> RaopSession,
        ): RaopSession {
            val airPlay2 = when (version) {
                AirPlayVersion.AIRPLAY_1 -> false
                AirPlayVersion.AIRPLAY_2 -> true
                AirPlayVersion.AUTOMATIC -> receiver.capabilities.supportsAirPlay2
            }
            val reason = try {
                return session(airPlay2).apply { open(groupTimestamp, groupLatencyFrames, initialVolumeLevel) }
            } catch (e: ReceiverBusyException) {
                throw e
            } catch (e: ReceiverUnreachableException) {
                // A link fault: AirPlay 1 would meet the same one.
                throw e
            } catch (e: AuthenticationException) {
                if (!airPlay2 || version == AirPlayVersion.AIRPLAY_2 || receiver.requiresPassword) throw e
                e.message ?: e::class.simpleName
            } catch (e: RaopProtocolException) {
                // Only protocol-level AirPlay 2 rejections trigger permanent AirPlay 1 fallback;
                // transient Wi-Fi timeouts/EOF must retry AirPlay 2 rather than pinning AirPlay 1 on disk.
                if (!airPlay2 || version == AirPlayVersion.AIRPLAY_2) throw e
                e.message ?: e::class.simpleName
            }
            log.log(LogCategory.RTSP, "AirPlay 2 handshake failed ($reason); falling back to AirPlay 1")
            return session(false).apply {
                airPlay2FallbackReason = reason
                open(groupTimestamp, groupLatencyFrames, initialVolumeLevel)
            }
        }

        private const val KEEP_ALIVE_FAILURES_BEFORE_LOST = 2

        private const val VOLUME_REASSERT_DELAY_MILLIS = 3_000L

        /** AirPlay 2's keep-alive, at pyatv's pace. */
        private const val FEEDBACK_INTERVAL_MILLIS = 2_000L

        private const val AIRPLAY2_SAMPLE_RATE = 44_100
        private const val STREAM_TYPE_REALTIME = 96
        private const val COMPRESSION_ALAC = 2

        /** ALAC/44100/16/2, as a bit index in `/info` and as the mask SETUP takes. */
        private const val ALAC_44100_16_2 = 18
        private const val ALAC_44100_16_2_MASK = 1 shl ALAC_44100_16_2

        /** A locally administered MAC-shaped id, new each session: we have no stable one to offer. */
        private fun randomDeviceId(): String {
            val bytes = ByteArray(6).also { SecureRandom().nextBytes(it) }
            bytes[0] = ((bytes[0].toInt() and 0xFC) or 0x02).toByte()
            return bytes.joinToString(":") { "%02X".format(Locale.US, it) }
        }
    }
}

/** How long a session waits on a receiver before acting; see `RaopSession.watchLink`. */
class LinkTimings(
    /** AirPlay 1's keep-alive interval. */
    val keepAliveIntervalMillis: Long = 10_000L,
    /** How long one RTSP request waits for its reply. */
    val rtspReadTimeoutMillis: Int = 10_000,
)
