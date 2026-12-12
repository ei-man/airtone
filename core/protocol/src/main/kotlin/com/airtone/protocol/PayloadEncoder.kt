package com.airtone.protocol

/** Turns a packet of interleaved 16-bit PCM into an RTP payload; lossless only. */
interface PayloadEncoder : AutoCloseable {

    /** Largest payload this encoder can emit, for buffer sizing. */
    val maxPayloadBytes: Int

    /** SDP attribute lines describing this format, without the `a=` prefix. */
    val sdpAttributes: List<String>

    /**
     * Encodes [frames] frames of interleaved 16-bit samples from [input] into
     * [output], returning the byte count written.
     */
    fun encode(input: ShortArray, frames: Int, output: ByteArray): Int
}
