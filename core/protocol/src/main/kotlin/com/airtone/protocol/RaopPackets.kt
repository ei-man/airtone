package com.airtone.protocol

/**
 * Wire formats for the RAOP RTP channels.
 *
 * All multi-byte fields are big-endian. Layouts follow what real receivers
 * parse (cross-checked against shairport-sync's reader and philippe44's
 * sender), which is the authority here -- there is no normative spec.
 */
object RaopPackets {

    /** Frames per audio packet. Fixed by RAOP; receivers assume it. */
    const val FRAMES_PER_PACKET = 352

    const val AUDIO_HEADER_BYTES = 12
    const val SYNC_BYTES = 20
    const val TIMING_BYTES = 32

    private const val PAYLOAD_AUDIO = 0x60
    private const val PAYLOAD_SYNC = 0x54
    private const val PAYLOAD_TIMING_REQUEST = 0x52
    private const val PAYLOAD_TIMING_RESPONSE = 0x53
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

    /** True if [packet] is a retransmit request. Handled in a later milestone. */
    fun isResendRequest(packet: ByteArray, length: Int): Boolean =
        length >= 4 && (packet[1].toInt() and 0x7F) == 0x55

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
