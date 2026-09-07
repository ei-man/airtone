package com.airtone.dlna

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The 44-byte RIFF header for 16-bit PCM of unknown length. Both size fields
 * are `0xFFFFFFFF`, the convention for a live stream: each target receiver was
 * measured playing past any real length a header could have declared.
 */
object WavHeader {

    const val BYTES = 44
    const val BITS_PER_SAMPLE = 16

    fun live(sampleRate: Int, channels: Int): ByteArray {
        val blockAlign = channels * BITS_PER_SAMPLE / 8
        return ByteBuffer.allocate(BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(-1)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(sampleRate * blockAlign)
            putShort(blockAlign.toShort())
            putShort(BITS_PER_SAMPLE.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(-1)
        }.array()
    }
}
