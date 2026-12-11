package com.airtone.protocol

import com.airtone.model.AudioSink

/**
 * Wire formats for the RAOP RTP channels.
 *
 * Big-endian. There is no normative spec: layouts follow what receivers parse
 * (shairport-sync's reader, philippe44's sender).
 */
object RaopPackets {

    /** Frames per audio packet. Fixed by RAOP; receivers assume it. */
    const val FRAMES_PER_PACKET = AudioSink.FRAMES_PER_PACKET

    const val AUDIO_HEADER_BYTES = 12
    const val SYNC_BYTES = 20
    const val TIMING_BYTES = 32

    /** A resent packet is the original behind this header. */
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
     * Writes the 12-byte audio header into [out]. The marker resets the
     * receiver's buffers, so only on the first packet.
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
     * Writes a SYNC packet into [out], tying our RTP clock to NTP: at [ntpNow]
     * the receiver should play `timestamp - latencyFrames`, where [timestamp] is
     * the next packet's. [isFirst] sets 0x10.
     */
    fun writeSync(
        out: ByteArray,
        timestamp: Int,
        latencyFrames: Int,
        ntpNow: Long,
        isFirst: Boolean,
    ) {
        out[0] = (0x80 or if (isFirst) 0x10 else 0x00).toByte()
        out[1] = (PAYLOAD_SYNC or MARKER).toByte()
        // Sequence is fixed at 7 for sync packets.
        writeShort(out, 2, 7)
        writeInt(out, 4, timestamp - latencyFrames)
        writeLong(out, 8, ntpNow)
        writeInt(out, 16, timestamp)
    }

    fun sync(
        timestamp: Int,
        latencyFrames: Int,
        ntpNow: Long,
        isFirst: Boolean,
    ): ByteArray = ByteArray(SYNC_BYTES).also {
        writeSync(it, timestamp, latencyFrames, ntpNow, isFirst)
    }

    fun isTimingRequest(packet: ByteArray, length: Int): Boolean =
        length >= TIMING_BYTES &&
            (packet[1].toInt() and 0x7F) == PAYLOAD_TIMING_REQUEST

    fun isResendRequest(packet: ByteArray, length: Int): Boolean =
        // Need 6 bytes so resendFirstSequence(packet) at offset 4..5 cannot overrun a short datagram.
        length >= 6 && (packet[1].toInt() and 0x7F) == PAYLOAD_RESEND_REQUEST

    fun resendFirstSequence(packet: ByteArray): Int = readShort(packet, 4)

    /** At least one, so a malformed count doesn't ignore a real loss. */
    fun resendCount(packet: ByteArray, length: Int): Int =
        if (length < RESEND_REQUEST_BYTES) 1 else maxOf(1, readShort(packet, 6))

    /**
     * Writes the wrapper a resent packet needs on the control channel. The
     * original follows unchanged: its sequence and timestamp place it.
     */
    fun writeRetransmitHeader(out: ByteArray) {
        out[0] = 0x80.toByte()
        out[1] = (PAYLOAD_RESEND_RESPONSE or MARKER).toByte()
        // Senders put 1 here and receivers ignore it; the sequence that
        // matters is the one inside the wrapped packet.
        writeShort(out, 2, 1)
    }

    /**
     * Writes the reply to a timing request into [out]: [receiveNtp] sampled on
     * arrival, [transmitNtp] just before sending, and the request's transmit
     * time echoed.
     */
    fun writeTimingResponse(
        out: ByteArray,
        request: ByteArray,
        receiveNtp: Long,
        transmitNtp: Long,
    ) {
        out[0] = 0x80.toByte()
        out[1] = (PAYLOAD_TIMING_RESPONSE or MARKER).toByte()
        writeShort(out, 2, 7)
        writeInt(out, 4, 0)
        System.arraycopy(request, 24, out, 8, 8)
        writeLong(out, 16, receiveNtp)
        writeLong(out, 24, transmitNtp)
    }

    fun timingResponse(
        request: ByteArray,
        receiveNtp: Long,
        transmitNtp: Long,
    ): ByteArray = ByteArray(TIMING_BYTES).also {
        writeTimingResponse(it, request, receiveNtp, transmitNtp)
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
