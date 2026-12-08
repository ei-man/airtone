package com.airtone.protocol

/**
 * ALAC's "escape" frames: valid ALAC carrying raw 16-bit stereo samples, with
 * no compression. For JVM tests against real receivers, where the native
 * encoder cannot load.
 */
class UncompressedAlacEncoder : PayloadEncoder {
    override val maxPayloadBytes: Int = (HEADER_BITS + RaopPackets.FRAMES_PER_PACKET * 32 + END_BITS + 7) / 8

    override val sdpAttributes: List<String> = listOf(
        "rtpmap:96 AppleLossless",
        "fmtp:96 352 0 16 40 10 14 2 255 0 0 44100",
    )

    override fun encode(input: ShortArray, frames: Int, output: ByteArray): Int {
        require(frames == RaopPackets.FRAMES_PER_PACKET) { "partial frames are not supported here" }
        var acc = 0L
        var bits = 0
        var out = 0
        fun put(value: Int, width: Int) {
            acc = (acc shl width) or (value.toLong() and ((1L shl width) - 1))
            bits += width
            while (bits >= 8) {
                bits -= 8
                output[out++] = (acc ushr bits).toByte()
            }
        }
        // Channel pair element, instance 0, 12 unused bits, no size, no shift, escape.
        put(0b001, 3); put(0, 4); put(0, 12); put(0, 1); put(0, 2); put(1, 1)
        for (i in 0 until frames * 2) put(input[i].toInt(), 16)
        put(0b111, 3)
        if (bits > 0) output[out++] = (acc shl (8 - bits)).toByte()
        return out
    }

    override fun close() = Unit

    private companion object {
        const val HEADER_BITS = 23
        const val END_BITS = 3
    }
}
