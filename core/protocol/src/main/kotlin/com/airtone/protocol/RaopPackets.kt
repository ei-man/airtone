package com.airtone.protocol

import com.airtone.model.AudioSink

/**
 * Wire formats for the RAOP RTP channels.
 *
 * All multi-byte fields are big-endian. Layouts follow what real receivers
 * parse (cross-checked against shairport-sync's reader and philippe44's
 * sender), which is the authority here -- there is no normative spec.
 */
object RaopPackets {

    /** Frames per audio packet. Fixed by RAOP; receivers assume it. */
    const val FRAMES_PER_PACKET = AudioSink.FRAMES_PER_PACKET

    const val AUDIO_HEADER_BYTES = 12
    const val SYNC_BYTES = 20
    const val TIMING_BYTES = 32

    /**
     * A retransmitted packet is the original wrapped in a four-byte header.
     * Receivers strip exactly this much and parse what follows as an ordinary
     * audio packet.
     */
    const val RETRANSMIT_HEADER_BYTES = 4

    /** A resend request is `0x80 0xd5`, its own sequence, then first + count. */
    const val RESEND_REQUEST_BYTES = 8

    private const val PAYLOAD_AUDIO = 0x60
    private const val PAYLOAD_SYNC = 0x54
    private const val PAYLOAD_TIMING_REQUEST = 0x52
    private const val PAYLOAD_TIMING_RESPONSE = 0x53
    private const val PAYLOAD_RESEND_REQUEST = 0x55
    private const val PAYLOAD_RESEND_RESPONSE = 0x56
    private const val MARKER = 0x80

    /**
     * Writes the 12-byte audio header into [out].
     *
     * The marker bit is set on the very first packet of a session; receivers
     * use it to reset their buffers, so setting it on any later packet would
     * cause an audible glitch.
     */
    fun writeAudioHeader(
        out: ByteArray,
        sequence: Int,
        timestamp: Int,
        ssrc: Int,
        isFirst: Boolean,
    ) {
        out[0] = 0x80.toByte()
        out[1] = (PAYLOAD_AUDIO or if (isFirst) MARKER else 0).toByte()
        writeShort(out, 2, sequence)
        writeInt(out, 4, timestamp)
        writeInt(out, 8, ssrc)
    }

    /**
     * Builds a SYNC packet, the anchor that ties our RTP clock to our NTP
     * clock.
     *
     * [timestamp] is the RTP time of the next audio packet we will send;
     * `timestamp - latencyFrames` is the frame the receiver should be playing
     * at [ntpNow]. The gap between them is the receiver's buffer depth, so it
     * is the latency figure the receiver reported at RECORD.
     *
     * [isFirst] sets 0x10 in the first byte, marking the initial sync of a
     * session.
     */
    fun sync(
        timestamp: Int,
        latencyFrames: Int,
        ntpNow: Long,
        isFirst: Boolean,
    ): ByteArray {
        val out = ByteArray(SYNC_BYTES)
        out[0] = (0x80 or if (isFirst) 0x10 else 0x00).toByte()
        out[1] = (PAYLOAD_SYNC or MARKER).toByte()
        // Sequence is fixed at 7 for sync packets.
        writeShort(out, 2, 7)
        writeInt(out, 4, timestamp - latencyFrames)
        writeLong(out, 8, ntpNow)
        writeInt(out, 16, timestamp)
        return out
    }

    /** True if [packet] is a timing request from the receiver. */
    fun isTimingRequest(packet: ByteArray, length: Int): Boolean =
        length >= TIMING_BYTES &&
            (packet[1].toInt() and 0x7F) == PAYLOAD_TIMING_REQUEST

    /** True if [packet] is a retransmit request. */
    fun isResendRequest(packet: ByteArray, length: Int): Boolean =
        length >= 4 && (packet[1].toInt() and 0x7F) == PAYLOAD_RESEND_REQUEST

    /** The first sequence number a resend request is asking for. */
    fun resendFirstSequence(packet: ByteArray): Int = readShort(packet, 4)

    /**
     * How many consecutive packets the request covers.
     *
     * Clamped to at least one: a receiver asking for zero packets is
     * meaningless, and treating a malformed count as "none" would silently
     * ignore a real loss.
     */
    fun resendCount(packet: ByteArray, length: Int): Int =
        if (length < RESEND_REQUEST_BYTES) 1 else maxOf(1, readShort(packet, 6))

    /**
     * Writes the four-byte wrapper a retransmitted packet needs, in front of
     * space for the original packet itself.
     *
     * The retransmission goes out on the *control* channel, not the audio one,
     * so it needs its own header to say what it is; the receiver strips these
     * four bytes and parses the rest as the audio packet it missed. Nothing in
     * the original may be rewritten — its sequence number and timestamp are
     * how the receiver puts it back in the right place.
     */
    fun writeRetransmitHeader(out: ByteArray) {
        out[0] = 0x80.toByte()
        out[1] = (PAYLOAD_RESEND_RESPONSE or MARKER).toByte()
        // Senders put 1 here and receivers ignore it; the sequence that
        // matters is the one inside the wrapped packet.
        writeShort(out, 2, 1)
    }

    /**
     * Builds the reply to a timing request.
     *
     * The receiver measures round-trip delay from these three values, so
     * [receiveNtp] must be sampled when the request arrived and [transmitNtp]
     * as close to the send as possible. The request's own transmit time (its
     * last 8 bytes) is echoed back as the reference.
     */
    fun timingResponse(
        request: ByteArray,
        receiveNtp: Long,
        transmitNtp: Long,
    ): ByteArray {
        val out = ByteArray(TIMING_BYTES)
        out[0] = 0x80.toByte()
        out[1] = (PAYLOAD_TIMING_RESPONSE or MARKER).toByte()
        writeShort(out, 2, 7)
        // out[4..7] stays zero.
        System.arraycopy(request, 24, out, 8, 8)
        writeLong(out, 16, receiveNtp)
        writeLong(out, 24, transmitNtp)
        return out
    }

    private fun readShort(packet: ByteArray, offset: Int): Int =
        ((packet[offset].toInt() and 0xFF) shl 8) or (packet[offset + 1].toInt() and 0xFF)

    private fun writeShort(out: ByteArray, offset: Int, value: Int) {
        out[offset] = (value ushr 8).toByte()
        out[offset + 1] = value.toByte()
    }

    private fun writeInt(out: ByteArray, offset: Int, value: Int) {
        out[offset] = (value ushr 24).toByte()
        out[offset + 1] = (value ushr 16).toByte()
        out[offset + 2] = (value ushr 8).toByte()
        out[offset + 3] = value.toByte()
    }

    private fun writeLong(out: ByteArray, offset: Int, value: Long) {
        for (i in 0 until 8) {
            out[offset + i] = (value ushr (56 - i * 8)).toByte()
        }
    }
}
