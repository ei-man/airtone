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
 * Audio is sent as it is captured, in real time. The receiver plays
 * `latencyFrames` behind the newest packet, so that gap is its buffer and
 * fills naturally at start-up without us having to burst.
 *
 * A session does not own its RTP timeline. Every packet's timestamp is passed
 * in by the caller, so several sessions can be driven from one counter and play
 * the same frame at the same instant; [open] takes that counter, and
 * [nextTimestamp] reports where this session has got to. A lone session is just
 * the case where the group has one member.
 *
 * Threading: [sendFrames] is called only from the audio thread. [primeTo] is
 * called from the thread that opened or joined the session, never the audio
 * thread. RTSP calls can also come from the UI (volume) and the keep-alive
 * thread, so they are serialised on [rtspLock]; the socket and its CSeq counter
 * are not reentrant.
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
    /** How far ahead of playback to run; see [BufferDepth]. */
    private val bufferDepth: BufferDepth = BufferDepth.AUTOMATIC,
    /**
     * Called once when the link to the receiver is judged dead — a failed send,
     * or keep-alives that stop being answered. The session does not act on it
     * itself: reconnecting means re-resolving the receiver and rebuilding the
     * capture pipeline, which is the service's business, not the protocol's.
     */
    private val onLinkFailure: (Throwable) -> Unit = {},
    /** Which AirPlay to speak; see [AirPlayVersion]. */
    private val airPlayVersion: AirPlayVersion = AirPlayVersion.AUTOMATIC,
    /** Builds the payload encoder. A seam for JVM tests, where the native ALAC encoder cannot load. */
    private val encoderFactory: (AudioCodec, Int) -> PayloadEncoder = ::defaultEncoder,
) : ReceiverSession {

    private val password = password
    private var client = RtspClient(receiver.host, receiver.port, password, log.sinkFor(LogCategory.RTSP))
    private val rtspLock = Any()

    /**
     * Held for each packet built and sent, and to free the encoder. The audio
     * thread fans out over a snapshot of the group, so a session being closed
     * can still be mid-packet; freeing the native encoder under it would be a
     * use-after-free.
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
     * The RTP time of the next packet this session will send.
     *
     * Set by [open] — from the NTP clock for a first session, from the group's
     * counter for a joiner — and advanced by every [sendFrames]. Read from
     * another thread while a join catches up, hence volatile.
     *
     * Not seeded randomly: every path through [open] overwrites it before a
     * packet goes out, and a random start would only mask a path that did not.
     */
    @Volatile override var nextTimestamp: Int = 0
        private set

    /** The rate this session streams at. Everything in a group must agree on it. */
    override val sampleRate: Int get() = receiver.capabilities.sampleRate

    /**
     * The buffer depth the receiver reported at RECORD, or null if it reported
     * none — which both target receivers do. Kept distinct from
     * [targetLatencyFrames] so the UI never presents our own default as
     * something the receiver said.
     */
    var advertisedLatencyFrames: Int? = null
        private set

    /**
     * The depth actually held, after applying the buffer-depth setting. This is
     * what goes in SYNC and what the priming fills, so it is the real answer to
     * "how far ahead of the speaker are we".
     */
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

    /**
     * The last packets sent, so a receiver that missed one can have it again.
     * Sized from the buffer depth: a receiver can only usefully ask for
     * something still inside its own buffer.
     */
    private var packetRing: PacketRing? = null

    /** Scratch for a retransmission: the wrapper plus the original packet. */
    private lateinit var retransmitBuffer: ByteArray

    /** Packets sent so far, for the statistics view. */
    @Volatile override var packetsSent: Long = 0L
        private set

    /** Resend requests seen from the receiver. */
    @Volatile var resendRequests: Long = 0L
        private set

    /** Packets actually put back on the wire in answer to those requests. */
    @Volatile var packetsResent: Long = 0L
        private set

    /**
     * Requests for packets the ring had already evicted.
     *
     * Distinct from a plain resend request on purpose: a served request is a
     * dropout avoided, a miss is a dropout that will be heard. A rising miss
     * count means the ring is too shallow for the loss pattern, which is a
     * different problem from packet loss itself.
     */
    @Volatile var resendMisses: Long = 0L
        private set

    /**
     * Round trip of the last RTSP keep-alive, or null before the first one.
     *
     * This is TCP rather than the audio path, so it overstates a lossy link
     * slightly — but it is a real measurement against the real receiver, and
     * RAOP gives the sender nothing better: the receiver queries our clock and
     * keeps the resulting offset to itself.
     */
    @Volatile var roundTripMillis: Double? = null
        private set

    /** Clock queries from the receiver; zero means it never engaged. */
    @Volatile var timingRequests: Long = 0L
        private set

    /**
     * True while the RTSP channel has stopped answering but audio is still
     * going out. Reported rather than acted on: see [startKeepAlive].
     */
    @Volatile var controlChannelDegraded: Boolean = false
        private set

    /**
     * Suppresses [ControlChannelSilentException] entirely, so only a failed
     * send can end this session.
     *
     * Set by the service once it has learned, the expensive way, that this
     * receiver stops answering RTSP mid-stream and reconnecting does not fix
     * it. At that point tearing the session down is pure loss: it is a
     * guaranteed gap in the audio in exchange for a session that will wedge
     * again on the same schedule.
     */
    @Volatile var tolerateControlSilence: Boolean = false

    @Volatile var syncsSent: Long = 0L
        private set

    /** Audio bytes on the wire, headers included. Drives the bitrate reading. */
    @Volatile override var bytesSent: Long = 0L
        private set

    /**
     * Runs the full handshake and starts the auxiliary channels. Throws
     * [ReceiverBusyException], [AuthenticationException] or
     * [RaopProtocolException] on failure.
     *
     * With no arguments this session anchors its own timeline: the counter
     * starts from the NTP clock, the depth is negotiated from the buffer-depth
     * setting, and priming lands it at `anchor + depth`.
     *
     * With both arguments it joins an existing one. [groupTimestamp] is the RTP
     * time the group's next packet will carry and [groupLatencyFrames] the
     * depth every member of the group holds; the counter starts
     * [groupLatencyFrames] behind and primes forward, so it finishes standing
     * exactly where the group is. Both or neither: a joiner that negotiated its
     * own depth would be told to play the same frame at a different instant,
     * which is an echo.
     *
     * [initialVolumeLevel] is written to the receiver during the handshake, in
     * the order a working sender uses, so the speaker never plays a note at a
     * level nobody chose. Required, and with no default of its own: what an
     * unheard-of speaker should start at is the app's policy, not the
     * protocol's.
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
            // The caller never gets a session that failed to open, so nobody
            // else will free its sockets, threads and encoder. Not running, so
            // no TEARDOWN and no read timeout spent on it.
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
                openWith(candidate, groupTimestamp, groupLatencyFrames, initialVolumeLevel)
                return
            } catch (e: ReceiverBusyException) {
                throw e // Retrying with another codec cannot help.
            } catch (e: ReceiverUnreachableException) {
                throw e // No connection means no codec can be tried; let the
                // reconnect layer retry the link rather than burning candidates.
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

        // Two channels, not capabilities.channels, and that is a decision
        // rather than an oversight.
        //
        // We always send stereo: both encoders are constructed above without a
        // channel argument and so default to two (PayloadEncoder.kt), the SDP
        // advertises L16/../2, and the capture itself is stereo. `ch` is parsed
        // and shown in the details view; it is deliberately not acted on.
        //
        // Refusing a receiver that advertises `ch=1` would be the tidy-looking
        // move and is the wrong one. An advertised value is a candidate, not a
        // promise -- exactly the lesson Capabilities.codecPreferenceOrder
        // records for `cn`, where a receiver advertising PCM accepts the whole
        // handshake and plays silence. A receiver claiming mono may well take
        // stereo happily, and refusing on the strength of a TXT key would lock
        // out working hardware to fix a fault nobody has observed. Downmixing
        // instead would mean a mix step, single-channel encoders and a
        // different SDP, for hardware that has never appeared on the network.
        //
        // So: send stereo, and say so in the log when the receiver asked for
        // something else, so that if a mono receiver ever does misbehave the
        // first clue points here instead of at another silent-receiver hunt.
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

        // The timing responder must be live *before* SETUP. Receivers probe
        // the advertised timing port as part of handling SETUP and wait for a
        // reply before answering; with nothing listening they simply never
        // respond, which looks identical to the request being ignored.
        running = true
        startResponders()

        serverPorts = client.setup(controlSocket.localPort, timingSocket.localPort)
        log.log(LogCategory.RTSP, "server ports: audio=${serverPorts.audio} control=${serverPorts.control} timing=${serverPorts.timing}")

        // For a joiner the reply is recorded and not consulted — the depth is
        // already the group's. The field is still populated because it is what
        // the UI shows as the receiver's own word, and "it did not say" has to
        // stay distinguishable from "nobody asked".
        advertisedLatencyFrames = client.record(sequence, nextTimestamp)
        settleDepth(groupLatencyFrames)
        startStreaming(groupTimestamp)
        sendInitialParameters(initialVolumeLevel)

        // Last, once nothing else will use the control connection from this
        // thread: it shares the socket, and a handshake slower than one
        // interval would otherwise have two threads reading the same stream.
        //
        // Skipped entirely for a receiver already known to close its control
        // channel after RECORD: every keep-alive would just block a full read
        // timeout and fail. The point of the keep-alive is to notice that
        // silence, and here we already know it, so there is nothing to notice
        // and no link failure to raise -- the audio simply plays on.
        if (!tolerateControlSilence) {
            keepAliveThread = startKeepAlive(KEEP_ALIVE_INTERVAL_MILLIS) { client.keepAlive() }
        } else {
            log.log(
                LogCategory.RTSP,
                "${receiver.displayName} is known to close RTSP after RECORD; " +
                    "streaming without keep-alive",
            )
        }
    }

    /**
     * AirPlay 2 with transient pairing and NTP timing, ALAC only.
     *
     * Modelled on pyatv's sender, which a Denon AVC-X3800H was measured to
     * accept end to end: its control channel then stays up and volume works
     * mid-stream, neither of which holds for that receiver on AirPlay 1. The
     * receiver's `/info` listed ALAC and AAC-LC only; PCM stalls stream SETUP.
     * NTP rather than PTP because PTP needs UDP 319/320, which an app cannot bind.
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
                // pyatv's identity, which the receiver accepted; the AirPlay 1
                // path presents itself as iTunes for the same reason.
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

        val depthEstimate = groupLatencyFrames ?: RtpClock.alignDown(bufferDepth.framesFor(capabilities.sampleRate, null))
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

        // The receiver keeps this channel open and expects /feedback on it, so
        // unlike AirPlay 1 it is watched however this receiver behaved there.
        keepAliveThread = startKeepAlive(FEEDBACK_INTERVAL_MILLIS) { client.feedback() }

        // A Denon AVC-X3800H woken by AirPlay 2 applies its own stored level as
        // it switches to the stream. Once in five measured starts that landed
        // after ours (its `dvlc` event came second) and silently won, so the
        // level goes once more after the switch has settled -- unless the user
        // has moved it since.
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
     * HomeKit pair-setup M1-M4 with the fixed transient PIN, which yields a
     * shared secret without storing a pairing. Retried because the SRP byte
     * conventions of the two sides can disagree on a value with a leading zero;
     * a fresh key pair makes that vanishingly unlikely twice.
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
            client.connect()
        } catch (e: java.io.IOException) {
            // A connect failure is a property of the link, not the codec, so it
            // must not consume a codec candidate in the negotiation loop.
            throw ReceiverUnreachableException(receiver.displayName, e)
        }
    }

    private fun anchorTimeline(groupTimestamp: Int?, groupLatencyFrames: Int?) {
        if (groupLatencyFrames != null) {
            // A joiner takes the group's depth as given, before RECORD rather
            // than after it, because the counter it starts from is derived from
            // the depth and RECORD has to be told where the stream starts.
            require(groupLatencyFrames % RaopPackets.FRAMES_PER_PACKET == 0) {
                "group depth $groupLatencyFrames is not a whole number of packets"
            }
            targetLatencyFrames = groupLatencyFrames
            nextTimestamp = RtpClock.joinStart(groupTimestamp!!, targetLatencyFrames)
        } else {
            // Anchor the frame counter to the NTP clock rather than starting it at
            // random, so both clocks describe the same instant. Receivers can then
            // relate a packet's timestamp to wall time directly, without having to
            // rely solely on the offset carried in SYNC.
            nextTimestamp = NtpTime.toRtpTimestamp(NtpTime.now(), receiver.capabilities.sampleRate)
        }
    }

    private fun settleDepth(groupLatencyFrames: Int?) {
        val capabilities = receiver.capabilities
        if (groupLatencyFrames == null) {
            // Rounded down to a whole number of packets at the point of
            // assignment, so the prime and every later join catch-up move the
            // counter in packet-sized steps and a joiner priming from
            // `group - depth` can land on the group's timestamp exactly. At the
            // 2 s default this is 88000 frames, not 88200: the old code divided
            // by 352 when counting the prime and quietly sent 200 frames less
            // than it reported, which a real session's RECORD and metadata
            // rtptimes were measured disagreeing by.
            targetLatencyFrames = RtpClock.alignDown(
                bufferDepth.framesFor(capabilities.sampleRate, advertisedLatencyFrames),
            )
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
        // Only as deep as the buffer: the receiver cannot usefully ask for a
        // packet it has already played past. One extra packet of slack absorbs
        // a request that arrives just as the oldest slot is being reused.
        val ringPackets = targetLatencyFrames / RaopPackets.FRAMES_PER_PACKET + 2
        packetRing = PacketRing(ringPackets, packetBuffer.size)
        retransmitBuffer = ByteArray(RaopPackets.RETRANSMIT_HEADER_BYTES + packetBuffer.size)
        RaopPackets.writeRetransmitHeader(retransmitBuffer)
        log.log(LogCategory.RETX, "retransmit ring holds ${packetRing!!.capacity} packets")

        // Anchor the clock before any audio, so the receiver knows when the
        // first packet is meant to play.
        sendSync()

        // Both paths prime the same distance. For a joiner the target is the
        // group's own counter — `joinStart` put us exactly that far behind it —
        // so this lands the session standing where every other member already is.
        primeTo(groupTimestamp ?: (nextTimestamp + targetLatencyFrames))
    }

    private fun sendInitialParameters(initialVolumeLevel: Int) {
        // Order copied from a sender proven to work on this hardware:
        // progress first, then metadata, then volume. Receivers use progress to
        // decide there is anything to play at all, and one that never receives
        // it can accept the whole session and still stay silent.
        client.setProgress(start = nextTimestamp, current = nextTimestamp, end = nextTimestamp)
        sendMetadata(title = "AirTone", artist = "System audio", album = null)

        // Written, never read back. The sender owns the level: the app shows a
        // slider for a speaker long before there is a session to ask, so the
        // remembered level is the only one it can offer beforehand, and a
        // session that adopted the speaker's instead would contradict the
        // slider the user just set.
        volumeLevel = initialVolumeLevel.coerceIn(0, 100)
        client.setVolume(AirPlayVolume.levelToDecibels(volumeLevel))
        log.log(LogCategory.RTSP, "initial volume level $volumeLevel")
    }

    /** Level changes asked for since [open]; lets the start-up re-send stand aside. */
    @Volatile private var volumeChanges = 0

    /**
     * Encodes and sends one packet worth of interleaved 16-bit frames, stamped
     * [rtpTimestamp]. [frames] must be [RaopPackets.FRAMES_PER_PACKET].
     *
     * The timestamp is the caller's to choose rather than this session's to
     * count, so one counter can drive several sessions and every receiver plays
     * the same frame at the same instant.
     */
    override fun sendFrames(pcm: ShortArray, frames: Int, rtpTimestamp: Int) {
        synchronized(sendLock) {
            if (!running) return
            try {
                emit(pcm, frames, rtpTimestamp)
            } catch (e: java.io.IOException) {
                // UDP normally fails silently, so a send that actually throws
                // means the route is gone -- Wi-Fi dropped, or the interface
                // changed under an access-point roam. Worth a reconnect, not
                // worth killing the capture over.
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

        // Kept before the send rather than after, so a packet lost to a
        // transient send error is still available to retransmit.
        packetRing?.store(sequence, packetBuffer, total)

        // Advanced before the send, not after it. This slot is spent either
        // way, and a failed send that left the counter behind would anchor the
        // next sendSync() one packet in the past -- and would stall primeTo,
        // which advances only by watching this field.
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
     * The one metadata push there is: a fixed title sent during the handshake.
     * Called only from [openWith].
     *
     * There is deliberately no path for real track information. Reading what
     * another app is playing needs `MediaSessionManager`, which needs an
     * enabled `NotificationListenerService`, which needs the user to grant
     * notification access in Settings. That grant was judged not worth asking
     * for on top of everything else this app already has to request.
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
        // Wakes the keep-alive out of its sleep so it exits now rather than up
        // to one interval later. The receive loops exit when their sockets close.
        keepAliveThread?.interrupt()
        keepAliveThread = null

        // Only tear down a session that actually started; otherwise this
        // blocks for a full read timeout on an unresponsive receiver.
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
     *
     * The same mechanism is what lets a receiver join a stream already running:
     * silence is not only cheaper than real time, it is *free* of real time, so
     * a session minutes behind the group can be walked forward to it in a
     * burst. The gap must be a non-negative whole number of packets — which is
     * why the depth is aligned where it is assigned.
     *
     * Called from the thread that opened or joined the session, never the audio
     * thread: this blocks for as long as the burst takes.
     */
    override fun primeTo(target: Int) {
        val gap = RtpClock.framesBetween(nextTimestamp, target)
        if (gap <= 0) return
        require(gap % RaopPackets.FRAMES_PER_PACKET == 0) {
            "priming gap of $gap frames is not a whole number of packets"
        }

        // Equality, not ordering: the counter wraps, so "have we gone past it"
        // has no answer that survives the boundary while "are we exactly there"
        // does.
        //
        // A send that fails here fails the handshake or the join, and the
        // caller deals with it. Reporting it as a link failure instead would
        // send a session nobody has adopted yet down the reconnect path -- and
        // since a session reports once, the adopted one could never report
        // again: silent forever, and shown as streaming.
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
     * Discards a failed handshake so the next codec starts from a clean
     * socket. No TEARDOWN is sent: the session was never established, and a
     * receiver that just ignored SETUP will ignore TEARDOWN too, costing
     * another full read timeout before the retry.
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
        // A failed attempt may have got as far as priming; the next one is a
        // new stream to the receiver and must be marked as such.
        isFirstPacket = true
        isFirstSync = true
        runCatching { client.close() }
        closeEncoder()
        client = RtspClient(receiver.host, receiver.port, password, log.sinkFor(LogCategory.RTSP))
    }

    private fun closeEncoder() = synchronized(sendLock) {
        if (::encoder.isInitialized) runCatching { encoder.close() }
    }

    /**
     * Once per session, not per attempt: an abandoned attempt's responders
     * would stay blocked in `receive` on the same sockets, and every fallback
     * would add another pair. Until [close] they keep answering, which is
     * harmless between attempts.
     */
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
            timestamp = nextTimestamp,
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
     * Answers the receiver's clock queries. The receiver uses the round trip
     * to estimate our clock offset, so the reply must be prompt and the
     * receive timestamp taken as close to arrival as possible.
     */
    private fun startTimingResponder() = thread(name = "raop-timing", isDaemon = true) {
        val buffer = ByteArray(RaopPackets.TIMING_BYTES)
        while (!closed) {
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
                if (!closed) log.log(LogCategory.SYNC, "timing responder: ${e.message}")
            }
        }
    }

    /**
     * Answers the receiver's requests for packets it did not get.
     *
     * Wi-Fi loses packets, and one lost audio packet is 8 ms of silence unless
     * it is replaced in time. The receiver asks by sequence number as soon as it
     * notices the gap, which is well before its buffer reaches that point, so a
     * prompt reply is inaudible — this is the mechanism that turns ordinary
     * packet loss into nothing at all.
     *
     * Requests are answered on this thread rather than handed to a worker: the
     * reply is a copy out of the ring and one datagram, and any queue between
     * the request and the answer is latency the receiver cannot afford.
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

                // Per request, not per packet: a lossy minute can produce
                // hundreds of these, and the log has to stay readable.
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
            // AirPlay 2 wants the resent packet's own sequence in the wrapper,
            // as pyatv sends it: with the constant 1 AirPlay 1 gets away with, a
            // Denon AVC-X3800H asked for the same packet up to seven times.
            retransmitBuffer[2] = (sequence ushr 8).toByte()
            retransmitBuffer[3] = sequence.toByte()
        }
        return runCatching {
            // Answered on the control channel, which is where the request came
            // from and where the receiver expects it; the audio channel has no
            // way to express "this one is out of order and late".
            controlSocket.send(
                DatagramPacket(retransmitBuffer, total, address, serverPorts.control),
            )
            bytesSent += total
        }.isSuccess
    }

    /**
     * Keeps the RTSP session from timing out, and watches the link.
     *
     * The keep-alive is the only thing on the wire that must be answered — RTP
     * is fire-and-forget — which for a long time made it the sole judge of
     * whether the receiver was still there. It is not a good enough judge to
     * hold that job alone.
     *
     * A receiver in testing (a Denon AVR on Wi-Fi) stops answering
     * RTSP about ten seconds into every session while playing the audio
     * perfectly well. Two missed keep-alives used to condemn the link, so it
     * was torn down and rebuilt every 51 s, each cycle costing ~30 s of silence
     * — a full read timeout on the doomed TEARDOWN, a fresh handshake, and a
     * re-prime. Over eighteen minutes that was 22 reconnects and 17% of the
     * airtime spent silent, to fix a stream that was never broken. Meanwhile
     * every packet was going out on schedule and the receiver asked for not a
     * single retransmission.
     *
     * So the control channel going quiet now means the control channel is
     * quiet, and nothing more. Three things can still end a session: a send
     * that actually fails, which is the audio path itself reporting; the
     * receiver closing the control connection, which no amount of waiting
     * undoes; and the receiver falling *completely* silent — no replies, no
     * clock queries, no resend requests — for [LINK_SILENCE_TIMEOUT_NANOS].
     * Anything arriving from the receiver is proof it is alive and restarts
     * that clock.
     *
     * The silence backstop still exists because a receiver whose RAOP process
     * has died leaves the host answering ARP, so sends keep succeeding and
     * nothing else would ever notice.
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
                // The full request-to-reply time on the control connection: the
                // only round trip to the receiver we can actually observe.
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

                // A hang-up, unlike silence, never passes. A receiver that rejoined
                // Wi-Fi closed RTSP and went quiet while its clock queries kept the
                // silence backstop below from ever firing.
                if (client.closedByReceiver && !tolerateControlSilence) {
                    reportLinkFailure(ControlChannelClosedException(receiver.displayName, error))
                    return@thread
                }

                if (consecutiveFailures == KEEP_ALIVE_FAILURES_BEFORE_DEGRADED) {
                    silentSinceNanos = System.nanoTime()
                    trafficAtSilence = receiverTraffic()
                    controlChannelDegraded = true
                    // A stale reading here would be worse than none: the round
                    // trip is measured on the channel that just stopped working.
                    roundTripMillis = null
                    log.log(
                        LogCategory.NET,
                        "control channel to ${receiver.displayName} unresponsive; " +
                            "audio continues",
                    )
                }

                if (silentSinceNanos != 0L) {
                    if (receiverTraffic() != trafficAtSilence) {
                        // It spoke. Whatever is wrong with RTSP, the receiver is
                        // alive and listening, so start counting silence again.
                        silentSinceNanos = System.nanoTime()
                        trafficAtSilence = receiverTraffic()
                    } else if (!tolerateControlSilence &&
                        System.nanoTime() - silentSinceNanos >= LINK_SILENCE_TIMEOUT_NANOS
                    ) {
                        reportLinkFailure(ControlChannelSilentException(receiver.displayName))
                        return@thread
                    }
                }
            }
            lastKeepAliveNanos = System.nanoTime()
        }
    }

    /**
     * Everything the receiver has sent us, of any kind. Only the total matters:
     * it is used as a liveness tripwire, not a rate.
     */
    private fun receiverTraffic(): Long = timingRequests + resendRequests

    /** True once the link has been reported dead, so it is reported only once. */
    @Volatile private var linkFailureReported = false

    private fun reportLinkFailure(cause: Throwable) {
        if (linkFailureReported || !running) return
        linkFailureReported = true
        log.log(LogCategory.NET, "link to ${receiver.displayName} lost: ${cause.message}")
        // Dispatched off-thread: this is reached from the audio thread on a
        // failed send, and the handler reconnects, which must never stall
        // capture. One receiver going away cannot be allowed to interrupt the
        // packets still going to the others.
        thread(name = "raop-link-failure", isDaemon = true) { onLinkFailure(cause) }
    }

    private companion object {
        val SYNC_INTERVAL_NANOS = 1_000_000_000L
        const val KEEP_ALIVE_INTERVAL_MILLIS = 10_000L

        /**
         * Two missed keep-alives before the channel counts as degraded. One is
         * routine on Wi-Fi and saying anything about it would be noise.
         */
        const val KEEP_ALIVE_FAILURES_BEFORE_DEGRADED = 2

        /**
         * How long the receiver may say nothing at all — no RTSP reply, no
         * clock query, no resend request — before the link is called dead.
         *
         * Generous on purpose. It is only reached when every channel has gone
         * quiet, and the cost of being wrong is a torn-down session that was
         * playing fine. A receiver that is merely slow gets to prove itself;
         * one that has genuinely gone takes two minutes to be declared so,
         * which nobody is waiting on, because by then there is no audio either
         * way.
         */
        const val LINK_SILENCE_TIMEOUT_NANOS = 120_000_000_000L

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

private fun defaultEncoder(codec: AudioCodec, sampleRate: Int): PayloadEncoder = when (codec) {
    AudioCodec.PCM -> PcmPayloadEncoder(sampleRate = sampleRate)
    AudioCodec.ALAC -> AlacPayloadEncoder(sampleRate = sampleRate)
    else -> throw RaopProtocolException("Refusing lossy codec $codec")
}
