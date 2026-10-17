package com.airtone.protocol

import com.airtone.log.LogCategory
import com.airtone.log.ProtocolLog
import com.airtone.model.AirPlayVersion
import com.airtone.model.AirPlayVolume
import com.airtone.model.AudioCodec
import com.airtone.model.BufferDepth
import com.airtone.model.EncryptionType
import com.airtone.model.Receiver
import com.airtone.model.ReceiverSession
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.SecureRandom
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * One streaming session to a receiver: RTSP control plus the three UDP
 * channels RAOP uses.
 *
 * Audio is sent in real time as it is captured; the receiver plays
 * `latencyFrames` behind the newest packet.
 *
 * The caller supplies every packet's timestamp, so one counter can drive
 * several sessions that play the same frame at the same instant.
 *
 * Threading: [sendFrames] runs on the audio thread, [primeTo] on the thread
 * that opened or joined the session. RTSP calls also come from the UI and the
 * keep-alive, so they are serialised on [rtspLock].
 */
class RaopSession(
    private val receiver: Receiver,
    password: String? = null,
    private val log: ProtocolLog,
    /** The first format to try, from settings; null follows the receiver. */
    private val codecOverride: AudioCodec? = null,
    /** How far ahead of playback to run; see [BufferDepth]. */
    private val bufferDepth: BufferDepth = BufferDepth.DEFAULT,
    /** Called once when the link is judged dead ([startKeepAlive]); the caller reconnects. */
    private val onLinkFailure: (Throwable) -> Unit = {},
    /** Which AirPlay to speak; see [AirPlayVersion]. */
    private val airPlayVersion: AirPlayVersion = AirPlayVersion.AUTOMATIC,
    /** Builds the payload encoder. A seam for JVM tests, where the native ALAC encoder cannot load. */
    private val encoderFactory: (AudioCodec, Int) -> PayloadEncoder = ::defaultEncoder,
    /** How patient to be with a quiet receiver. A seam for tests; the defaults are the real ones. */
    private val linkTimings: LinkTimings = LinkTimings(),
) : ReceiverSession {

    private val password = password
    private var client = RtspClient(receiver.host, receiver.port, password, log.sinkFor(LogCategory.RTSP))
    private val rtspLock = Any()

    /**
     * Held per packet and to free the encoder: a session being closed can still
     * be mid-packet on the audio thread, and freeing the native encoder under it
     * would be a use-after-free.
     */
    private val sendLock = Any()

    private val audioSocket = DatagramSocket()
    private val controlSocket = DatagramSocket()
    private val timingSocket = DatagramSocket()

    private val address: InetAddress = InetAddress.getByName(receiver.host)

    private lateinit var encoder: PayloadEncoder
    private lateinit var serverPorts: ServerPorts

    private val ssrc = Random.nextInt()
    private var sequence = Random.nextInt(0, 0xFFFF)
    private var isFirstPacket = true
    private var isFirstSync = true

    /**
     * The RTP time of the next packet. Set by [open] (from the NTP clock, or the
     * group's counter for a joiner) and advanced by every send.
     */
    @Volatile override var nextTimestamp: Int = 0
        private set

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

    /** The format actually negotiated. */
    lateinit var codec: AudioCodec
        private set

    /** 2 once an AirPlay 2 handshake has succeeded; 1 otherwise. */
    @Volatile var protocolVersion: Int = 1
        private set

    /** Why AirPlay 2 was given up for AirPlay 1 during [open], or null if it was not. */
    var airPlay2FallbackReason: String? = null
        private set

    /** AirPlay 2 only: the per-session key every audio payload is sealed with. */
    private var audioCipher: ChaCha20Poly1305? = null
    private val audioNonce = ByteArray(ChaCha20Poly1305.NONCE_BYTES)
    private var audioNonceCounter = 0L
    private var eventChannel: AirPlay2EventChannel? = null

    @Volatile private var running = false

    /** Set once by [close]; the UDP responders live until then, across attempts. */
    @Volatile private var closed = false
    private var respondersStarted = false
    private var keepAliveThread: Thread? = null
    private var lastSyncNanos = 0L
    private var lastKeepAliveNanos = 0L

    private lateinit var packetBuffer: ByteArray

    /** The last packets sent, for resends; as deep as the receiver's buffer. */
    private var packetRing: PacketRing? = null

    /** Scratch for a retransmission: the wrapper plus the original packet. */
    private lateinit var retransmitBuffer: ByteArray

    @Volatile override var packetsSent: Long = 0L
        private set

    /** Resend requests seen from the receiver. */
    @Volatile var resendRequests: Long = 0L
        private set

    /** Packets put back on the wire in answer. */
    @Volatile var packetsResent: Long = 0L
        private set

    /** Requests for packets already evicted: each one is an audible dropout. */
    @Volatile var resendMisses: Long = 0L
        private set

    /**
     * Round trip of the last RTSP keep-alive. TCP, not the audio path, but RAOP
     * gives the sender nothing better.
     */
    @Volatile var roundTripMillis: Double? = null
        private set

    /** Clock queries from the receiver; zero means it never engaged. */
    @Volatile var timingRequests: Long = 0L
        private set

    /** RTSP has stopped answering but audio still goes out; see [startKeepAlive]. */
    @Volatile var controlChannelDegraded: Boolean = false
        private set

    @Volatile var syncsSent: Long = 0L
        private set

    /** Audio bytes on the wire, headers included. */
    @Volatile override var bytesSent: Long = 0L
        private set

    /**
     * Runs the full handshake and starts the auxiliary channels. Throws
     * [ReceiverBusyException], [AuthenticationException] or
     * [RaopProtocolException] on failure.
     *
     * Without group arguments the session anchors its own timeline from the NTP
     * clock. With them it joins: it starts [groupLatencyFrames] behind
     * [groupTimestamp] and primes forward to stand where the group is.
     *
     * [initialVolumeLevel] is written during the handshake, so the speaker
     * never plays at a level nobody chose.
     */
    fun open(
        groupTimestamp: Int? = null,
        groupLatencyFrames: Int? = null,
        initialVolumeLevel: Int,
    ) {
        require((groupTimestamp == null) == (groupLatencyFrames == null)) {
            "a joiner needs both the group timestamp and the group's depth, or neither"
        }
        try {
            negotiate(groupTimestamp, groupLatencyFrames, initialVolumeLevel)
        } catch (t: Throwable) {
            // Nobody else will free it. Not running, so no TEARDOWN is sent.
            running = false
            close()
            throw t
        }
    }

    private fun negotiate(groupTimestamp: Int?, groupLatencyFrames: Int?, initialVolumeLevel: Int) {
        val capabilities = receiver.capabilities

        val tryAirPlay2 = when (airPlayVersion) {
            AirPlayVersion.AIRPLAY_1 -> false
            AirPlayVersion.AIRPLAY_2 -> true
            AirPlayVersion.AUTOMATIC -> capabilities.supportsAirPlay2
        }
        if (tryAirPlay2) {
            try {
                openAirPlay2(groupTimestamp, groupLatencyFrames, initialVolumeLevel)
                return
            } catch (e: ReceiverBusyException) {
                throw e
            } catch (e: ReceiverUnreachableException) {
                throw e
            } catch (e: Exception) {
                abandonAttempt()
                if (airPlayVersion == AirPlayVersion.AIRPLAY_2) throw e
                // Most likely a receiver that insists on PTP timing, which needs
                // ports 319/320 an app cannot bind; AirPlay 1 needs neither.
                airPlay2FallbackReason = e.message ?: e::class.simpleName
                log.log(LogCategory.RTSP, "AirPlay 2 handshake failed ($airPlay2FallbackReason); falling back to AirPlay 1")
            }
        }

        // An override goes first even if not advertised, since advertising and
        // playing differ (Capabilities.codecPreferenceOrder). The rest stay as
        // fallbacks, so a bad override can't stop streaming altogether.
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
                openWith(candidate, groupTimestamp, groupLatencyFrames, initialVolumeLevel)
                return
            } catch (e: ReceiverBusyException) {
                throw e // Retrying with another codec cannot help.
            } catch (e: ReceiverUnreachableException) {
                throw e // A link fault: no codec can help.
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

    private fun openWith(
        candidate: AudioCodec,
        groupTimestamp: Int?,
        groupLatencyFrames: Int?,
        initialVolumeLevel: Int,
    ) {
        val capabilities = receiver.capabilities
        codec = candidate

        encoder = encoderFactory(candidate, capabilities.sampleRate)
        packetBuffer = ByteArray(RaopPackets.AUDIO_HEADER_BYTES + encoder.maxPayloadBytes)
        payloadScratch = ByteArray(encoder.maxPayloadBytes)

        // Always stereo, whatever `ch` says: an advertised value is a candidate,
        // not a promise, and refusing on a TXT key would lock out hardware that
        // plays stereo fine. Logged, so a mono receiver that misbehaves points here.
        silenceScratch = ShortArray(RaopPackets.FRAMES_PER_PACKET * 2)
        if (capabilities.channels != 2) {
            log.log(
                LogCategory.RTSP,
                "${receiver.displayName} advertises ch=${capabilities.channels}; " +
                    "sending stereo anyway",
            )
        }

        anchorTimeline(groupTimestamp, groupLatencyFrames)
        connect()
        client.options()

        // Receivers offering MFi-SAP reject ANNOUNCE with 403 until this runs.
        if (capabilities.encryptionTypes.any { it == EncryptionType.MFI }) {
            log.log(LogCategory.RTSP, "receiver advertises et=4, running auth-setup")
            client.authSetup()
        }

        client.announce(buildSdp())

        // Live before SETUP: receivers query our clock while handling it, and
        // never answer if nothing replies.
        running = true
        startResponders()

        serverPorts = client.setup(controlSocket.localPort, timingSocket.localPort)
        log.log(LogCategory.RTSP, "server ports: audio=${serverPorts.audio} control=${serverPorts.control} timing=${serverPorts.timing}")

        // Recorded for the UI even for a joiner, whose depth is the group's.
        advertisedLatencyFrames = client.record(sequence, nextTimestamp)
        settleDepth(groupLatencyFrames)
        startStreaming(groupTimestamp)
        sendInitialParameters(initialVolumeLevel)

        // Last: it shares the control socket with the handshake.
        keepAliveThread = startKeepAlive(linkTimings.keepAliveIntervalMillis) { client.keepAlive() }
    }

    /**
     * AirPlay 2 with transient pairing and NTP timing, ALAC only.
     *
     * Modelled on pyatv's sender. ALAC because `/info` commonly lists only ALAC
     * and AAC-LC, and PCM then stalls stream SETUP. NTP because PTP needs UDP
     * 319/320, which an app can't bind.
     */
    private fun openAirPlay2(groupTimestamp: Int?, groupLatencyFrames: Int?, initialVolumeLevel: Int) {
        val capabilities = receiver.capabilities
        if (capabilities.sampleRate != AIRPLAY2_SAMPLE_RATE) {
            throw RaopProtocolException("AirPlay 2 is only spoken at $AIRPLAY2_SAMPLE_RATE Hz")
        }
        codec = AudioCodec.ALAC
        encoder = encoderFactory(AudioCodec.ALAC, capabilities.sampleRate)
        packetBuffer = ByteArray(
            RaopPackets.AUDIO_HEADER_BYTES + encoder.maxPayloadBytes + ChaCha20Poly1305.TAG_BYTES + AUDIO_NONCE_TRAILER_BYTES,
        )
        payloadScratch = ByteArray(encoder.maxPayloadBytes)
        silenceScratch = ShortArray(RaopPackets.FRAMES_PER_PACKET * 2)

        anchorTimeline(groupTimestamp, groupLatencyFrames)
        client = RtspClient(
            receiver.host, receiver.port, password, log.sinkFor(LogCategory.RTSP),
            userAgent = RtspClient.AIRPLAY2_USER_AGENT,
        )
        connect()
        client.addressSessionBySender = true

        val info = client.info()
        @Suppress("UNCHECKED_CAST")
        val streamFormats = ((info["supportedAudioFormatsExtended"] as? Map<String, Any?>)?.get("audioStream") as? List<*>)
            ?.mapNotNull { (it as? Number)?.toInt() }
        if (streamFormats != null && ALAC_44100_16_2 !in streamFormats) {
            throw RaopProtocolException("receiver streams no ALAC over AirPlay 2 (formats $streamFormats)")
        }

        val secret = pairTransient()
        client.enableEncryption(
            writeKey = Hkdf.sha512(secret, "Control-Salt", "Control-Write-Encryption-Key"),
            readKey = Hkdf.sha512(secret, "Control-Salt", "Control-Read-Encryption-Key"),
        )

        // As on AirPlay 1, the receiver queries our clock as part of SETUP.
        running = true
        startResponders()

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
                "name" to "AirTone",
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

        val depthEstimate = groupLatencyFrames ?: RtpClock.alignDown(bufferDepth.framesFor(capabilities.sampleRate))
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
                        "latencyMax" to maxOf(88200, depthEstimate),
                        "latencyMin" to 11025,
                        "shk" to streamKey,
                        "spf" to RaopPackets.FRAMES_PER_PACKET,
                        "sr" to capabilities.sampleRate,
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
        serverPorts = ServerPorts(audio = dataPort, control = controlPort, timing = receiverTimingPort)
        audioCipher = ChaCha20Poly1305(streamKey)
        audioNonceCounter = 0
        protocolVersion = 2
        log.log(LogCategory.RTSP, "AirPlay 2 server ports: audio=$dataPort control=$controlPort timing=$receiverTimingPort")

        advertisedLatencyFrames = client.recordAirPlay2()
        client.flush(sequence, nextTimestamp)
        settleDepth(groupLatencyFrames)
        startStreaming(groupTimestamp)
        sendInitialParameters(initialVolumeLevel)

        // The receiver keeps this channel open and expects /feedback on it.
        keepAliveThread = startKeepAlive(FEEDBACK_INTERVAL_MILLIS) { client.feedback() }

        // A receiver woken by AirPlay 2 can apply its stored level after ours,
        // so send it again once settled, unless the user has moved it since.
        thread(name = "airplay2-volume", isDaemon = true) {
            Thread.sleep(VOLUME_REASSERT_DELAY_MILLIS)
            if (running && volumeChanges == 0) {
                val level = volumeLevel
                setVolumeLevel(level)
                log.log(LogCategory.RTSP, "volume level $level sent again after start-up")
            }
        }
    }

    /**
     * HomeKit pair-setup M1-M4 with the transient PIN: a shared secret without a
     * stored pairing. Retried because the two sides' SRP encodings can disagree
     * on a value with a leading zero.
     */
    private fun pairTransient(): ByteArray {
        var lastError = "no attempt"
        repeat(PAIRING_ATTEMPTS) {
            client.pairingPost("/pair-pin-start", ByteArray(0))
            val m2 = Tlv8.decode(
                client.pairingPost(
                    "/pair-setup",
                    Tlv8.encode(Tlv8.METHOD to byteArrayOf(0), Tlv8.STATE to byteArrayOf(1), Tlv8.FLAGS to byteArrayOf(TRANSIENT_FLAG)),
                ),
            )
            m2[Tlv8.ERROR]?.let { throw RaopProtocolException("pair-setup refused (error ${it.firstOrNull()})") }
            val salt = m2[Tlv8.SALT] ?: throw RaopProtocolException("pair-setup sent no salt")
            val serverKey = m2[Tlv8.PUBLIC_KEY] ?: throw RaopProtocolException("pair-setup sent no public key")

            val srp = SrpClient(TRANSIENT_PIN)
            srp.process(salt, serverKey)
            val m4 = Tlv8.decode(
                client.pairingPost(
                    "/pair-setup",
                    Tlv8.encode(Tlv8.STATE to byteArrayOf(3), Tlv8.PUBLIC_KEY to srp.publicKey, Tlv8.PROOF to srp.proof),
                ),
            )
            val error = m4[Tlv8.ERROR]
            val proof = m4[Tlv8.PROOF]
            when {
                error != null -> lastError = "receiver rejected our proof (error ${error.firstOrNull()})"
                proof != null && !srp.verifyServerProof(proof) -> lastError = "receiver's proof did not verify"
                else -> {
                    log.log(LogCategory.RTSP, "paired (transient)")
                    return srp.sessionKey
                }
            }
            log.log(LogCategory.RTSP, "pairing attempt failed: $lastError")
        }
        throw RaopProtocolException("transient pairing failed: $lastError")
    }

    private fun connect() {
        try {
            client.connect(readTimeoutMillis = linkTimings.rtspReadTimeoutMillis)
        } catch (e: java.io.IOException) {
            // A link fault, so it must not use up a codec candidate.
            throw ReceiverUnreachableException(receiver.displayName, e)
        }
    }

    private fun anchorTimeline(groupTimestamp: Int?, groupLatencyFrames: Int?) {
        if (groupLatencyFrames != null) {
            // Before RECORD, which needs the start the depth determines.
            require(groupLatencyFrames % RaopPackets.FRAMES_PER_PACKET == 0) {
                "group depth $groupLatencyFrames is not a whole number of packets"
            }
            targetLatencyFrames = groupLatencyFrames
            nextTimestamp = RtpClock.joinStart(groupTimestamp!!, targetLatencyFrames)
        } else {
            // From the NTP clock, so a timestamp relates to wall time directly.
            nextTimestamp = NtpTime.toRtpTimestamp(NtpTime.now(), receiver.capabilities.sampleRate)
        }
    }

    private fun settleDepth(groupLatencyFrames: Int?) {
        val capabilities = receiver.capabilities
        if (groupLatencyFrames == null) {
            // Whole packets, so a joiner priming from `group - depth` lands on
            // the group's timestamp exactly.
            targetLatencyFrames = RtpClock.alignDown(bufferDepth.framesFor(capabilities.sampleRate))
        }
        log.log(
            LogCategory.RTSP,
            "negotiated $codec over AirPlay $protocolVersion, receiver advertises " +
                (advertisedLatencyFrames?.let {
                    "$it frames (${it * 1000 / capabilities.sampleRate} ms)"
                } ?: "no latency") +
                "; holding $targetLatencyFrames frames " +
                "(${targetLatencyFrames * 1000 / capabilities.sampleRate} ms, ${bufferDepth.label})",
        )
    }

    private fun startStreaming(groupTimestamp: Int?) {
        // As deep as the buffer, plus slack for a request racing slot reuse.
        val ringPackets = targetLatencyFrames / RaopPackets.FRAMES_PER_PACKET + 2
        packetRing = PacketRing(ringPackets, packetBuffer.size)
        retransmitBuffer = ByteArray(RaopPackets.RETRANSMIT_HEADER_BYTES + packetBuffer.size)
        RaopPackets.writeRetransmitHeader(retransmitBuffer)
        log.log(LogCategory.RETX, "retransmit ring holds ${packetRing!!.capacity} packets")

        // A joiner primes to the group's counter, `joinStart` having put it one
        // depth behind.
        val primed = groupTimestamp ?: (nextTimestamp + targetLatencyFrames)

        // Before any audio, and for where priming ends, so it agrees with every
        // later SYNC.
        sendSync(primed)
        primeTo(primed)
    }

    private fun sendInitialParameters(initialVolumeLevel: Int) {
        // Progress, metadata, volume, as working senders do. A receiver that
        // never gets progress can accept the session and stay silent.
        client.setProgress(start = nextTimestamp, current = nextTimestamp, end = nextTimestamp)
        sendMetadata(title = "AirTone", artist = "System audio", album = null)

        // Written, never read back: the app owns the level, and shows it before
        // any session exists.
        volumeLevel = initialVolumeLevel.coerceIn(0, 100)
        client.setVolume(AirPlayVolume.levelToDecibels(volumeLevel))
        log.log(LogCategory.RTSP, "initial volume level $volumeLevel")
    }

    /** Level changes asked for since [open]; lets the start-up re-send stand aside. */
    @Volatile private var volumeChanges = 0

    /**
     * Encodes and sends one packet of interleaved 16-bit frames, stamped
     * [rtpTimestamp]. [frames] must be [RaopPackets.FRAMES_PER_PACKET].
     */
    override fun sendFrames(pcm: ShortArray, frames: Int, rtpTimestamp: Int) {
        synchronized(sendLock) {
            if (!running) return
            try {
                emit(pcm, frames, rtpTimestamp)
            } catch (e: java.io.IOException) {
                // UDP fails silently, so a throw means the route is gone: reconnect.
                reportLinkFailure(e)
            }
        }
    }

    /** One packet, and a failed send is the caller's to deal with. */
    private fun emit(pcm: ShortArray, frames: Int, rtpTimestamp: Int) {
        val payloadBytes = encoder.encode(pcm, frames, payloadScratch)
        RaopPackets.writeAudioHeader(packetBuffer, sequence, rtpTimestamp, ssrc, isFirstPacket)

        val cipher = audioCipher
        val total = if (cipher == null) {
            System.arraycopy(payloadScratch, 0, packetBuffer, RaopPackets.AUDIO_HEADER_BYTES, payloadBytes)
            RaopPackets.AUDIO_HEADER_BYTES + payloadBytes
        } else {
            // AirPlay 2: the payload sealed with the stream key, the RTP
            // timestamp and SSRC as AAD, and the nonce's counter half appended.
            ChaCha20Poly1305.counterNonce(audioNonceCounter++, audioNonce)
            val sealed = cipher.seal(
                audioNonce, packetBuffer, 4, 8,
                payloadScratch, 0, payloadBytes,
                packetBuffer, RaopPackets.AUDIO_HEADER_BYTES,
            )
            val end = RaopPackets.AUDIO_HEADER_BYTES + sealed
            System.arraycopy(audioNonce, 4, packetBuffer, end, AUDIO_NONCE_TRAILER_BYTES)
            end + AUDIO_NONCE_TRAILER_BYTES
        }

        // Before the send, so a packet lost to a send error can still be resent.
        packetRing?.store(sequence, packetBuffer, total)

        // Before the send: the slot is spent either way, and a counter left
        // behind would skew the next SYNC and stall primeTo.
        nextTimestamp = rtpTimestamp + frames

        audioSocket.send(DatagramPacket(packetBuffer, total, address, serverPorts.audio))

        isFirstPacket = false
        sequence = (sequence + 1) and 0xFFFF
        packetsSent++
        bytesSent += total

        val now = System.nanoTime()
        if (now - lastSyncNanos >= SYNC_INTERVAL_NANOS) sendSync()
    }

    /** Last known receiver level, 0-100. */
    @Volatile
    override var volumeLevel: Int = AirPlayVolume.DEFAULT_LEVEL
        private set

    /** Sets the receiver's volume from a 0-100 level. */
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
     * A fixed title, sent during the handshake. No real track information:
     * reading it needs notification access, not worth asking for.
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
        val wasRunning = running
        running = false
        closed = true
        // Wakes the keep-alive so it exits now; the receive loops end with their sockets.
        keepAliveThread?.interrupt()
        keepAliveThread = null

        // Only if started: otherwise it waits a full read timeout for nothing.
        if (wasRunning) synchronized(rtspLock) { runCatching { client.teardown() } }
        runCatching { client.close() }
        eventChannel?.close()
        runCatching { audioSocket.close() }
        runCatching { controlSocket.close() }
        runCatching { timingSocket.close() }
        closeEncoder()
        log.log(
            LogCategory.RTP,
            "session closed: $packetsSent packets, $syncsSent syncs, " +
                "$timingRequests timing requests, $resendRequests resend requests " +
                "($packetsResent packets resent, $resendMisses too old)",
        )
    }

    // -- internals -----------------------------------------------------------

    /**
     * Sends silence until [nextTimestamp] reaches [target].
     *
     * SYNC asks for the frame from `latencyFrames` ago, which live capture
     * doesn't have. Unprimed, the receiver waits for it and stays silent while
     * reporting itself playing. Priming also walks a joiner forward to the
     * group in a burst. The gap must be whole packets.
     *
     * Blocks for the burst, so never on the audio thread.
     */
    override fun primeTo(target: Int) {
        val gap = RtpClock.framesBetween(nextTimestamp, target)
        if (gap <= 0) return
        require(gap % RaopPackets.FRAMES_PER_PACKET == 0) {
            "priming gap of $gap frames is not a whole number of packets"
        }

        // Equality, not ordering: the counter wraps.
        //
        // A failed send here fails the handshake, not the link: a session
        // reports a link failure once, and one spent before adoption would
        // leave it silent but shown as streaming.
        var sent = 0
        while (running && nextTimestamp != target) {
            synchronized(sendLock) { emit(silenceScratch, RaopPackets.FRAMES_PER_PACKET, nextTimestamp) }
            sent++
        }
        if (sent > 0) {
            log.log(
                LogCategory.RTP,
                "primed $sent silent packets (${sent * RaopPackets.FRAMES_PER_PACKET} frames)",
            )
        }
    }

    /**
     * Discards a failed handshake so the next codec starts clean. No TEARDOWN:
     * a receiver that ignored SETUP would ignore it too, costing a read timeout.
     */
    private fun abandonAttempt() {
        running = false
        packetRing = null
        keepAliveThread?.interrupt()
        keepAliveThread = null
        eventChannel?.close()
        eventChannel = null
        audioCipher = null
        audioNonceCounter = 0L
        protocolVersion = 1
        // The next attempt is a new stream, even if this one got to priming.
        isFirstPacket = true
        isFirstSync = true
        runCatching { client.close() }
        closeEncoder()
        client = RtspClient(receiver.host, receiver.port, password, log.sinkFor(LogCategory.RTSP))
    }

    private fun closeEncoder() = synchronized(sendLock) {
        if (::encoder.isInitialized) runCatching { encoder.close() }
    }

    /** Once per session, not per attempt, or every fallback would add another pair. */
    private fun startResponders() {
        if (respondersStarted) return
        respondersStarted = true
        startTimingResponder()
        startControlListener()
    }

    /** Scratch payload buffer; reused so the audio path never allocates. */
    private lateinit var payloadScratch: ByteArray

    /** A packet of zeroes for [primeTo]; allocated once beside [payloadScratch]. */
    private lateinit var silenceScratch: ShortArray

    private fun buildSdp(): String = buildString {
        val capabilities = receiver.capabilities
        append("v=0\r\n")
        // Receiver in o=, sender in c=, as iTunes does. Backwards, but expected.
        append("o=iTunes ${Random.nextInt(Int.MAX_VALUE)} 0 IN IP4 ${receiver.host}\r\n")
        append("s=iTunes\r\n")
        append("c=IN IP4 ${client.localAddress}\r\n")
        append("t=0 0\r\n")
        append("m=audio 0 RTP/AVP 96\r\n")
        encoder.sdpAttributes.forEach { append("a=$it\r\n") }
        require(capabilities.preferredEncryption?.txtValue == 0) {
            "Only unencrypted RAOP is supported"
        }
    }

    private fun sendSync(timestamp: Int = nextTimestamp) {
        val packet = RaopPackets.sync(
            timestamp = timestamp,
            latencyFrames = targetLatencyFrames,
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
     * Answers the receiver's clock queries. It estimates our offset from the
     * round trip, so reply promptly and timestamp on arrival.
     */
    private fun startTimingResponder() = thread(name = "raop-timing", isDaemon = true) {
        val buffer = ByteArray(RaopPackets.TIMING_BYTES)
        while (!closed) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                timingSocket.receive(packet)
                val receivedAt = NtpTime.now()
                if (!RaopPackets.isTimingRequest(buffer, packet.length)) continue

                // None at all means the receiver never accepted the stream.
                timingRequests++
                if (timingRequests <= 3) log.log(LogCategory.SYNC, "timing request #$timingRequests from ${packet.address}")

                val reply = RaopPackets.timingResponse(buffer, receivedAt, NtpTime.now())
                timingSocket.send(
                    DatagramPacket(reply, reply.size, packet.address, packet.port),
                )
            } catch (e: Exception) {
                if (!closed) log.log(LogCategory.SYNC, "timing responder: ${e.message}")
            }
        }
    }

    /**
     * Answers the receiver's requests for packets it lost; answered in time,
     * the loss is inaudible. On this thread, as a queue would only add latency.
     */
    private fun startControlListener() = thread(name = "raop-control", isDaemon = true) {
        val buffer = ByteArray(1024)
        while (!closed) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                controlSocket.receive(packet)
                if (!RaopPackets.isResendRequest(buffer, packet.length)) continue

                resendRequests++
                val first = RaopPackets.resendFirstSequence(buffer)
                val count = RaopPackets.resendCount(buffer, packet.length)
                var served = 0
                var missed = 0
                for (offset in 0 until count) {
                    if (retransmit((first + offset) and 0xFFFF)) served++ else missed++
                }
                packetsResent += served
                resendMisses += missed

                // Per request, not per packet, to keep the log readable.
                log.log(
                    LogCategory.RETX,
                    "resend seq $first x$count: $served sent" +
                        if (missed > 0) ", $missed too old" else "",
                )
            } catch (e: Exception) {
                if (!closed) log.log(LogCategory.NET, "control listener: ${e.message}")
            }
        }
    }

    /** Puts one buffered packet back on the wire. False if it is already gone. */
    private fun retransmit(sequence: Int): Boolean {
        val ring = packetRing ?: return false
        val length = ring.fetch(sequence, retransmitBuffer, RaopPackets.RETRANSMIT_HEADER_BYTES)
        if (length < 0) return false
        val total = RaopPackets.RETRANSMIT_HEADER_BYTES + length
        if (audioCipher != null) {
            // AirPlay 2 wants the packet's own sequence in the wrapper, as pyatv
            // sends; with AirPlay 1's constant 1, receivers ask again and again.
            retransmitBuffer[2] = (sequence ushr 8).toByte()
            retransmitBuffer[3] = sequence.toByte()
        }
        return runCatching {
            // On the control channel, where the receiver expects it.
            controlSocket.send(
                DatagramPacket(retransmitBuffer, total, address, serverPorts.control),
            )
            bytesSent += total
        }.isSuccess
    }

    /**
     * Keeps the RTSP session alive, and watches the link.
     *
     * A missed keep-alive isn't a dead link: on weak Wi-Fi a receiver can miss
     * RTSP replies for minutes while playing every packet. Only three things end
     * a session: a failed send, the receiver closing the control connection, or
     * total silence (no replies, clock queries or resend requests) for
     * [LinkTimings.silenceTimeoutMillis]. The last catches a dead RAOP process
     * on a host that still answers ARP, so sends keep succeeding.
     */
    private fun startKeepAlive(intervalMillis: Long, probe: () -> Unit) = thread(name = "raop-keepalive", isDaemon = true) {
        var consecutiveFailures = 0
        var silentSinceNanos = 0L
        var trafficAtSilence = 0L

        while (running) {
            try {
                Thread.sleep(intervalMillis)
            } catch (e: InterruptedException) {
                return@thread // Interrupted by close(); nothing left to do.
            }
            if (!running) break
            val startNanos = System.nanoTime()
            val result = synchronized(rtspLock) { runCatching { probe() } }
            result.onSuccess {
                roundTripMillis = (System.nanoTime() - startNanos) / 1_000_000.0
                if (consecutiveFailures > 0) {
                    log.log(LogCategory.RTSP, "keep-alive recovered after $consecutiveFailures failure(s)")
                }
                consecutiveFailures = 0
                silentSinceNanos = 0L
                controlChannelDegraded = false
            }.onFailure { error ->
                consecutiveFailures++
                log.log(
                    LogCategory.RTSP,
                    "keep-alive failed ($consecutiveFailures): ${error.message}",
                )

                // A hang-up, unlike silence, never passes.
                if (client.closedByReceiver) {
                    reportLinkFailure(ControlChannelClosedException(receiver.displayName, error))
                    return@thread
                }

                if (consecutiveFailures == KEEP_ALIVE_FAILURES_BEFORE_DEGRADED) {
                    silentSinceNanos = System.nanoTime()
                    trafficAtSilence = receiverTraffic()
                    controlChannelDegraded = true
                    // Measured on the channel that just stopped: worse than none.
                    roundTripMillis = null
                    log.log(
                        LogCategory.NET,
                        "control channel to ${receiver.displayName} unresponsive; " +
                            "audio continues",
                    )
                }

                if (silentSinceNanos != 0L) {
                    if (receiverTraffic() != trafficAtSilence) {
                        // It spoke, so it's alive: count silence afresh.
                        silentSinceNanos = System.nanoTime()
                        trafficAtSilence = receiverTraffic()
                    } else if (System.nanoTime() - silentSinceNanos >= linkTimings.silenceTimeoutMillis * 1_000_000) {
                        reportLinkFailure(ControlChannelSilentException(receiver.displayName))
                        return@thread
                    }
                }
            }
            lastKeepAliveNanos = System.nanoTime()
        }
    }

    /** Everything the receiver has sent us; only changes matter. */
    private fun receiverTraffic(): Long = timingRequests + resendRequests

    /** True once the link has been reported dead, so it is reported only once. */
    @Volatile private var linkFailureReported = false

    private fun reportLinkFailure(cause: Throwable) {
        if (linkFailureReported || !running) return
        linkFailureReported = true
        log.log(LogCategory.NET, "link to ${receiver.displayName} lost: ${cause.message}")
        // Off-thread: this can be the audio thread, and the handler reconnects.
        thread(name = "raop-link-failure", isDaemon = true) { onLinkFailure(cause) }
    }

    private companion object {
        val SYNC_INTERVAL_NANOS = 1_000_000_000L
        /** One missed keep-alive is routine on Wi-Fi. */
        const val KEEP_ALIVE_FAILURES_BEFORE_DEGRADED = 2

        const val VOLUME_REASSERT_DELAY_MILLIS = 3_000L

        /** AirPlay 2's keep-alive, at pyatv's pace. */
        const val FEEDBACK_INTERVAL_MILLIS = 2_000L

        const val AIRPLAY2_SAMPLE_RATE = 44_100
        const val STREAM_TYPE_REALTIME = 96
        const val COMPRESSION_ALAC = 2

        /** ALAC/44100/16/2, as a bit index in `/info` and as the mask SETUP takes. */
        const val ALAC_44100_16_2 = 18
        const val ALAC_44100_16_2_MASK = 1 shl ALAC_44100_16_2

        const val AUDIO_NONCE_TRAILER_BYTES = 8
        const val TRANSIENT_PIN = "3939"
        const val TRANSIENT_FLAG: Byte = 0x10
        const val PAIRING_ATTEMPTS = 3

        /** A locally administered MAC-shaped id, new each session: we have no stable one to offer. */
        fun randomDeviceId(): String {
            val bytes = ByteArray(6).also { SecureRandom().nextBytes(it) }
            bytes[0] = ((bytes[0].toInt() and 0xFC) or 0x02).toByte()
            return bytes.joinToString(":") { "%02X".format(it) }
        }

    }
}

/** How long a session waits on a receiver before acting; see `RaopSession.startKeepAlive`. */
class LinkTimings(
    /** AirPlay 1's keep-alive interval. */
    val keepAliveIntervalMillis: Long = 10_000L,
    /** How long one RTSP request waits for its reply. */
    val rtspReadTimeoutMillis: Int = 10_000,
    /**
     * How long the receiver may say nothing at all before the link is called
     * dead. Generous: being wrong tears down a session that was playing fine.
     */
    val silenceTimeoutMillis: Long = 120_000L,
)

private fun defaultEncoder(codec: AudioCodec, sampleRate: Int): PayloadEncoder = when (codec) {
    AudioCodec.PCM -> PcmPayloadEncoder(sampleRate = sampleRate)
    AudioCodec.ALAC -> AlacPayloadEncoder(sampleRate = sampleRate)
    else -> throw RaopProtocolException("Refusing lossy codec $codec")
}
