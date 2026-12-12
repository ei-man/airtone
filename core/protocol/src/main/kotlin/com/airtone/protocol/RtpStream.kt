package com.airtone.protocol

import com.airtone.log.LogCategory
import com.airtone.log.ProtocolLog
import com.airtone.model.RtpClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * The audio half of a RAOP session, built once the handshake has fixed
 * everything it needs: where to send, how payloads are sealed, how deep the
 * receiver buffers. Sends audio and SYNC, and answers resend requests on its
 * own thread until [close].
 *
 * [send] runs on the audio thread and [primeTo] on the thread that opened or
 * joined; both hold [sendLock], which [stop] takes too, so once it returns the
 * session can free the encoder.
 */
internal class RtpStream(
    private val address: InetAddress,
    private val ports: ServerPorts,
    private val audioSocket: DatagramSocket,
    private val controlSocket: DatagramSocket,
    private val encoder: PayloadEncoder,
    private val seal: PayloadSeal,
    /** AirPlay 2 wants each resend to carry its packet's own sequence, as pyatv sends. */
    private val resendCarriesSequence: Boolean,
    private val latencyFrames: Int,
    private var sequence: Int,
    firstTimestamp: Int,
    private val log: ProtocolLog,
) {
    private val sendLock = Any()
    private var closed = false

    private val ssrc = Random.nextInt()
    private val payload = ByteArray(encoder.maxPayloadBytes)
    private val packet = ByteArray(RaopPackets.AUDIO_HEADER_BYTES + encoder.maxPayloadBytes + seal.overheadBytes)
    private val silence = ShortArray(RaopPackets.FRAMES_PER_PACKET * 2)

    /** As deep as the receiver's buffer, plus slack for a request racing slot reuse. */
    private val ring = PacketRing(latencyFrames / RaopPackets.FRAMES_PER_PACKET + 2, packet.size)
    private val resend = ByteArray(RaopPackets.RETRANSMIT_HEADER_BYTES + packet.size)
        .also(RaopPackets::writeRetransmitHeader)
    private val audioDatagram = DatagramPacket(packet, packet.size, address, ports.audio)
    private val syncBuffer = ByteArray(RaopPackets.SYNC_BYTES)
    private val syncDatagram = DatagramPacket(syncBuffer, syncBuffer.size, address, ports.control)
    private val resendDatagram = DatagramPacket(resend, resend.size, address, ports.control)

    private var lastSyncNanos = 0L

    /** The RTP time of the next packet; advanced by every send. */
    @Volatile var nextTimestamp: Int = firstTimestamp
        private set

    @Volatile var packetsSent = 0L
        private set

    // Written from separate threads (audio vs resend); split to prevent lost updates on +=.
    @Volatile private var audioBytesSent = 0L
    @Volatile private var resentBytesSent = 0L

    /** Audio bytes on the wire, headers and resends included. */
    val bytesSent: Long get() = audioBytesSent + resentBytesSent

    @Volatile var syncsSent = 0L
        private set

    @Volatile var resendRequests = 0L
        private set

    @Volatile var packetsResent = 0L
        private set

    /** Requests for packets already evicted: each one is an audible dropout. */
    @Volatile var resendMisses = 0L
        private set

    init {
        log.log(LogCategory.RETX, "retransmit ring holds ${ring.capacity} packets")
        thread(name = "raop-control", isDaemon = true) { answerResends() }
    }

    /**
     * Encodes and sends one packet stamped [rtpTimestamp]. A failed send
     * throws: UDP fails silently, so a throw means the route is gone.
     */
    fun send(pcm: ShortArray, frames: Int, rtpTimestamp: Int) = synchronized(sendLock) {
        if (!closed) emit(pcm, frames, rtpTimestamp)
    }

    /**
     * Sends silence until [nextTimestamp] reaches [target], a whole number of
     * packets ahead.
     *
     * SYNC asks for the frame from `latencyFrames` ago, which live capture
     * doesn't have. Unprimed, the receiver waits for it and stays silent while
     * reporting itself playing. Priming also walks a joiner forward to the
     * group in a burst. Blocks for the burst, so never on the audio thread.
     */
    fun primeTo(target: Int): Int {
        val gap = RtpClock.framesBetween(nextTimestamp, target)
        if (gap <= 0) return 0
        require(gap % RaopPackets.FRAMES_PER_PACKET == 0) {
            "priming gap of $gap frames is not a whole number of packets"
        }
        // Equality, not ordering: the counter wraps.
        var sent = 0
        while (nextTimestamp != target) {
            synchronized(sendLock) {
                if (closed) return sent
                emit(silence, RaopPackets.FRAMES_PER_PACKET, nextTimestamp)
            }
            sent++
        }
        log.log(LogCategory.RTP, "primed $sent silent packets (${sent * RaopPackets.FRAMES_PER_PACKET} frames)")
        return sent
    }

    /** Tells the receiver which frame plays now; the first also opens playback. */
    fun sync(timestamp: Int = nextTimestamp) = synchronized(sendLock) {
        RaopPackets.writeSync(
            out = syncBuffer,
            timestamp = timestamp,
            latencyFrames = latencyFrames,
            ntpNow = NtpTime.now(),
            isFirst = syncsSent == 0L,
        )
        controlSocket.send(syncDatagram)
        syncsSent++
        lastSyncNanos = System.nanoTime()
    }

    /** Stops sending; no packet is mid-encode once it returns. The sockets and encoder are the session's. */
    fun stop() = synchronized(sendLock) {
        closed = true
    }

    private fun emit(pcm: ShortArray, frames: Int, rtpTimestamp: Int) {
        val length = encoder.encode(pcm, frames, payload)
        RaopPackets.writeAudioHeader(packet, sequence, rtpTimestamp, ssrc, isFirst = packetsSent == 0L)
        val total = seal.write(packet, payload, length)

        // Before the send, so a packet lost to a send error can still be resent.
        ring.store(sequence, packet, total)

        // Before the send: the slot is spent either way, and a counter left
        // behind would skew the next SYNC and stall primeTo.
        nextTimestamp = rtpTimestamp + frames
        sequence = (sequence + 1) and 0xFFFF

        audioDatagram.length = total
        audioSocket.send(audioDatagram)
        packetsSent++
        audioBytesSent += total

        if (System.nanoTime() - lastSyncNanos >= SYNC_INTERVAL_NANOS) sync()
    }

    /**
     * Answers the receiver's requests for packets it lost; answered in time,
     * the loss is inaudible. On this thread, as a queue would only add latency.
     * Ends when the session closes the socket.
     */
    private fun answerResends() {
        val buffer = ByteArray(1024)
        val request = DatagramPacket(buffer, buffer.size)
        while (!controlSocket.isClosed) {
            try {
                request.length = buffer.size
                controlSocket.receive(request)
                if (request.address != address) continue
                if (!RaopPackets.isResendRequest(buffer, request.length)) continue

                resendRequests++
                val first = RaopPackets.resendFirstSequence(buffer)
                val count = minOf(ring.capacity, RaopPackets.resendCount(buffer, request.length))
                var served = 0
                for (offset in 0 until count) {
                    if (retransmit((first + offset) and 0xFFFF)) served++
                }
                packetsResent += served
                resendMisses += count - served

                // Per request, not per packet, to keep the log readable.
                log.log(
                    LogCategory.RETX,
                    "resend seq $first x$count: $served sent" +
                        if (served < count) ", ${count - served} too old" else "",
                )
            } catch (e: Exception) {
                if (!controlSocket.isClosed) log.log(LogCategory.NET, "control listener: ${e.message}")
            }
        }
    }

    /** Puts one buffered packet back on the wire, on the control channel. False if it is already gone. */
    private fun retransmit(sequence: Int): Boolean {
        val length = ring.fetch(sequence, resend, RaopPackets.RETRANSMIT_HEADER_BYTES)
        if (length < 0) return false
        if (resendCarriesSequence) {
            // With AirPlay 1's constant 1 here, AirPlay 2 receivers ask again and again.
            resend[2] = (sequence ushr 8).toByte()
            resend[3] = sequence.toByte()
        }
        val total = RaopPackets.RETRANSMIT_HEADER_BYTES + length
        resendDatagram.length = total
        return runCatching {
            controlSocket.send(resendDatagram)
            resentBytesSent += total
        }.isSuccess
    }

    private companion object {
        const val SYNC_INTERVAL_NANOS = 1_000_000_000L
    }
}

/** How each audio payload is protected on the wire; fixed by the handshake. */
internal sealed interface PayloadSeal {
    /** Bytes a sealed payload can grow by. */
    val overheadBytes: Int

    /** Shown in the log after "negotiated ALAC over AirPlay n". */
    val description: String

    /** Writes [length] bytes of [payload] after the header in [packet]; returns the packet's length. */
    fun write(packet: ByteArray, payload: ByteArray, length: Int): Int

    /** AirPlay 1 without `et=1`. */
    object Clear : PayloadSeal {
        override val overheadBytes = 0
        override val description = ""

        override fun write(packet: ByteArray, payload: ByteArray, length: Int): Int {
            System.arraycopy(payload, 0, packet, RaopPackets.AUDIO_HEADER_BYTES, length)
            return RaopPackets.AUDIO_HEADER_BYTES + length
        }
    }

    /** AirPlay 1 with `et=1`: AES-CBC over whole blocks, in place. */
    class RsaAes(private val aes: RaopAes) : PayloadSeal {
        override val overheadBytes = 0
        override val description = ", RSA/AES-encrypted"

        /** ANNOUNCE's key and IV lines. */
        val sdpAttributes: List<String> get() = aes.sdpAttributes

        override fun write(packet: ByteArray, payload: ByteArray, length: Int): Int {
            System.arraycopy(payload, 0, packet, RaopPackets.AUDIO_HEADER_BYTES, length)
            aes.encrypt(packet, RaopPackets.AUDIO_HEADER_BYTES, length)
            return RaopPackets.AUDIO_HEADER_BYTES + length
        }
    }

    /**
     * AirPlay 2: sealed with the stream key, the RTP timestamp and SSRC as
     * AAD, and the nonce's counter half appended.
     */
    class ChaCha(streamKey: ByteArray) : PayloadSeal {
        private val cipher = ChaCha20Poly1305(streamKey)
        private val nonce = ByteArray(ChaCha20Poly1305.NONCE_BYTES)
        private var counter = 0L

        override val overheadBytes = ChaCha20Poly1305.TAG_BYTES + NONCE_TRAILER_BYTES
        override val description = ""

        override fun write(packet: ByteArray, payload: ByteArray, length: Int): Int {
            ChaCha20Poly1305.counterNonce(counter++, nonce)
            val sealed = cipher.seal(
                nonce, packet, 4, 8,
                payload, 0, length,
                packet, RaopPackets.AUDIO_HEADER_BYTES,
            )
            val end = RaopPackets.AUDIO_HEADER_BYTES + sealed
            System.arraycopy(nonce, 4, packet, end, NONCE_TRAILER_BYTES)
            return end + NONCE_TRAILER_BYTES
        }

        private companion object {
            const val NONCE_TRAILER_BYTES = 8
        }
    }
}

/**
 * Answers the receiver's clock queries until the session closes [socket]. It
 * estimates our offset from the round trip, so reply promptly and timestamp
 * on arrival.
 */
internal class TimingResponder(
    private val socket: DatagramSocket,
    private val expectedAddress: InetAddress,
    private val log: ProtocolLog,
) {

    /** Clock queries answered; none at all means the receiver never accepted the stream. */
    @Volatile var requests = 0L
        private set

    init {
        thread(name = "raop-timing", isDaemon = true) { answer() }
    }

    private fun answer() {
        val buffer = ByteArray(RaopPackets.TIMING_BYTES)
        val query = DatagramPacket(buffer, buffer.size)
        val reply = ByteArray(RaopPackets.TIMING_BYTES)
        val replyPacket = DatagramPacket(reply, reply.size)
        while (!socket.isClosed) {
            try {
                query.length = buffer.size
                socket.receive(query)
                val receivedAt = NtpTime.now()
                if (query.address != expectedAddress || !RaopPackets.isTimingRequest(buffer, query.length)) continue

                requests++
                if (requests <= 3) log.log(LogCategory.SYNC, "timing request #$requests from ${query.address}")

                RaopPackets.writeTimingResponse(reply, buffer, receivedAt, NtpTime.now())
                replyPacket.address = query.address
                replyPacket.port = query.port
                replyPacket.length = reply.size
                socket.send(replyPacket)
            } catch (e: Exception) {
                if (!socket.isClosed) log.log(LogCategory.SYNC, "timing responder: ${e.message}")
            }
        }
    }
}
