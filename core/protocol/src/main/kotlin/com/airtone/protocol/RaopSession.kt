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
import java.util.UUID
import java.util.concurrent.Executors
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
    encoderFactory: (Int) -> PayloadEncoder = { sampleRate -> AlacPayloadEncoder(sampleRate = sampleRate) },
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

    private val address: InetAddress = InetAddress.getByName(receiver.host)
    private val audioSocket = DatagramSocket()
    private val controlSocket = DatagramSocket()
    private val timingSocket = DatagramSocket()

    /** Live before SETUP: receivers query our clock while handling it, and never answer if nothing replies. */
    private val timing = TimingResponder(timingSocket, log)

    /** Freed by [close], after the stream has stopped using it. */
    private val encoder = encoderFactory(receiver.capabilities.sampleRate)

    /** The keep-alive and the start-up volume re-send. */
    private val scheduler = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "raop-keepalive").apply { isDaemon = true }
    }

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
    val timingRequests: Long get() = timing.requests

    /**
     * Round trip of the last RTSP keep-alive. TCP, not the audio path, but RAOP
     * gives the sender nothing better.
     */
    @Volatile var roundTripMillis: Double? = null
        private set

    @Volatile
    override var volumeLevel: Int = AirPlayVolume.DEFAULT_LEVEL
        private set

    /** Level changes asked for since [open]; lets the start-up re-send stand aside. */
    @Volatile private var volumeChanges = 0

    /** What a handshake settled. */
    private class Negotiated(
        val ports: ServerPorts,
        val seal: PayloadSeal,
        val advertisedLatencyFrames: Int?,
        val keepAliveIntervalMillis: Long,
        val keepAlive: RtspClient.() -> Unit,
    )

    /**
     * Runs the full handshake and starts streaming. Throws
     * [ReceiverBusyException], [AuthenticationException],
     * [ReceiverUnreachableException] or [RaopProtocolException] on failure, and
     * is closed by then.
     *
     * It starts [groupLatencyFrames] behind [groupTimestamp] and primes
     * forward to stand where the group is.
     *
     * [initialVolumeLevel] is written during the handshake, so the speaker
     * never plays at a level nobody chose.
     */
    fun open(groupTimestamp: Int, groupLatencyFrames: Int, initialVolumeLevel: Int) {
        check(phase.compareAndSet(Phase.NEW, Phase.OPENING)) { "a session opens once" }
        try {
            require(groupLatencyFrames % RaopPackets.FRAMES_PER_PACKET == 0) {
                "group depth $groupLatencyFrames is not a whole number of packets"
            }
            targetLatencyFrames = groupLatencyFrames
            start = RtpClock.joinStart(groupTimestamp, groupLatencyFrames)

            val negotiated = if (airPlay2) handshakeAirPlay2() else handshakeAirPlay1()
            advertisedLatencyFrames = negotiated.advertisedLatencyFrames
            logNegotiated(negotiated.seal)

            val stream = RtpStream(
                address = address,
                ports = negotiated.ports,
                audioSocket = audioSocket,
                controlSocket = controlSocket,
                encoder = encoder,
                seal = negotiated.seal,
                resendCarriesSequence = airPlay2,
                latencyFrames = targetLatencyFrames,
                sequence = initialSequence,
                firstTimestamp = start,
                log = log,
            )
            this.stream = stream

            // Before any audio, and for where priming ends, so it agrees with
            // every later SYNC. A failed send here fails the handshake.
            stream.sync(groupTimestamp)
            stream.primeTo(groupTimestamp)
            sendInitialParameters(initialVolumeLevel)

            if (!phase.compareAndSet(Phase.OPENING, Phase.OPEN)) {
                throw IOException("${receiver.displayName}: closed while opening")
            }
            watchLink(negotiated.keepAliveIntervalMillis, negotiated.keepAlive)
            if (airPlay2) reassertVolumeAfterStartUp()
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private fun handshakeAirPlay1(): Negotiated {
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
        client.options()

        // Receivers offering MFi-SAP reject ANNOUNCE with 403 until this runs.
        if (capabilities.encryptionTypes.any { it == EncryptionType.MFI }) {
            log.log(LogCategory.RTSP, "receiver advertises et=4, running auth-setup")
            client.authSetup()
        }

        client.announce(sdp(seal))
        val ports = client.setup(controlSocket.localPort, timingSocket.localPort)
        log.log(LogCategory.RTSP, "server ports: audio=${ports.audio} control=${ports.control} timing=${ports.timing}")

        // Recorded for the UI even for a joiner, whose depth is the group's.
        val advertised = client.record(initialSequence, start)
        return Negotiated(ports, seal, advertised, linkTimings.keepAliveIntervalMillis) { keepAlive() }
    }

    /**
     * AirPlay 2 with transient pairing and NTP timing, ALAC only.
     *
     * Modelled on pyatv's sender. ALAC because `/info` commonly lists only ALAC
     * and AAC-LC, and PCM then stalls stream SETUP. NTP because PTP needs UDP
     * 319/320, which an app can't bind.
     */
    private fun handshakeAirPlay2(): Negotiated {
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

        val deviceId = randomDeviceId()
        val base = client.setupPlist(
            mapOf(
                "deviceID" to deviceId,
                "sessionUUID" to UUID.randomUUID().toString().uppercase(),
                "timingPort" to timingSocket.localPort,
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
            eventChannel = AirPlay2EventChannel(receiver.host, port, secret, log.sinkFor(LogCategory.RTSP))
        }

        val streamKey = ByteArray(ChaCha20Poly1305.KEY_BYTES).also { SecureRandom().nextBytes(it) }
        val reply = client.setupPlist(
            mapOf(
                "streams" to listOf(
                    mapOf(
                        "audioFormat" to ALAC_44100_16_2_MASK,
                        "audioMode" to "default",
                        "controlPort" to controlSocket.localPort,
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
        client.flush(initialSequence, start)
        // The receiver keeps this channel open and expects /feedback on it.
        return Negotiated(
            ServerPorts(audio = dataPort, control = controlPort, timing = receiverTimingPort),
            PayloadSeal.ChaCha(streamKey),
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
        scheduler.schedule({
            if (volumeChanges == 0) {
                val level = volumeLevel
                setVolumeLevel(level)
                log.log(LogCategory.RTSP, "volume level $level sent again after start-up")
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
        stream?.primeTo(target)
    }

    override fun setSourceName(name: String) {
        sourceName = name
        if (phase.get() == Phase.OPEN) sendMetadata(title = senderName, artist = "", album = name)
    }

    override fun setVolumeLevel(level: Int) {
        volumeChanges++
        val clamped = level.coerceIn(0, 100)
        volumeLevel = clamped
        synchronized(rtspLock) {
            runCatching { client.setVolume(AirPlayVolume.levelToDecibels(clamped)) }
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
        scheduler.shutdownNow()
        // Takes the send lock, so no packet is mid-encode once it returns.
        stream?.stop()

        // Only once open: a failed handshake has nothing to tear down, and on a
        // dead link it would wait a full read timeout.
        if (was == Phase.OPEN) synchronized(rtspLock) { runCatching { client.teardown() } }
        runCatching { client.close() }
        eventChannel?.close()
        // Closing the sockets ends the resend and timing threads.
        runCatching { audioSocket.close() }
        runCatching { controlSocket.close() }
        runCatching { timingSocket.close() }
        runCatching { encoder.close() }
        log.log(
            LogCategory.RTP,
            "session closed: $packetsSent packets, $syncsSent syncs, " +
                "$timingRequests timing requests, $resendRequests resend requests " +
                "($packetsResent packets resent, $resendMisses too old)",
        )
    }

    private fun sdp(seal: PayloadSeal): String = buildString {
        append("v=0\r\n")
        // Receiver in o=, sender in c=, as iTunes does. Backwards, but expected.
        append("o=iTunes ${Random.nextInt(Int.MAX_VALUE)} 0 ${formatSdpAddress(receiver.host)}\r\n")
        append("s=iTunes\r\n")
        append("c=${formatSdpAddress(client.localAddress)}\r\n")
        append("t=0 0\r\n")
        append("m=audio 0 RTP/AVP 96\r\n")
        encoder.sdpAttributes.forEach { append("a=$it\r\n") }
        (seal as? PayloadSeal.RsaAes)?.sdpAttributes?.forEach { append("a=$it\r\n") }
    }

    /**
     * Keeps the RTSP session alive, and watches the link. One missed reply is
     * routine on Wi-Fi; [KEEP_ALIVE_FAILURES_BEFORE_LOST] in a row is a lost
     * link, and the caller reconnects, which also restores volume. The
     * receiver closing the connection is a [ReceiverHungUpException]: that is
     * how shairport-sync and Sonos drop a sender another device took over.
     */
    private fun watchLink(intervalMillis: Long, probe: RtspClient.() -> Unit) {
        var consecutiveFailures = 0
        scheduler.scheduleWithFixedDelay({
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
                        client.closedByReceiver -> reportLinkLost(ReceiverHungUpException(receiver.displayName, error))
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
            } catch (e: Exception) {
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
            return bytes.joinToString(":") { "%02X".format(it) }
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
