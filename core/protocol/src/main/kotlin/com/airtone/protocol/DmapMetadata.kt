package com.airtone.protocol

import java.io.ByteArrayOutputStream

/**
 * DMAP/DAAP encoding for track metadata.
 *
 * This is not cosmetic on the target hardware: a Sonos stays silent until it
 * has received metadata, so an initial blob must be sent right after RECORD or
 * no audio is ever heard.
 *
 * The format is nested tag/length/value: a four-character tag, a big-endian
 * 32-bit length, then the payload.
 */
object DmapMetadata {

    private const val CONTAINER = "mlit"
    private const val TITLE = "minm"
    private const val ARTIST = "asar"
    private const val ALBUM = "asal"

    fun encode(title: String?, artist: String?, album: String?): ByteArray {
        val children = ByteArrayOutputStream()
        title?.let { children.write(stringItem(TITLE, it)) }
        artist?.let { children.write(stringItem(ARTIST, it)) }
        album?.let { children.write(stringItem(ALBUM, it)) }
        return item(CONTAINER, children.toByteArray())
    }

    private fun stringItem(tag: String, value: String): ByteArray =
        item(tag, value.toByteArray(Charsets.UTF_8))

    private fun item(tag: String, payload: ByteArray): ByteArray {
        require(tag.length == 4) { "DMAP tags are four characters" }
        val out = ByteArray(8 + payload.size)
        for (i in 0 until 4) out[i] = tag[i].code.toByte()
        out[4] = (payload.size ushr 24).toByte()
        out[5] = (payload.size ushr 16).toByte()
        out[6] = (payload.size ushr 8).toByte()
        out[7] = payload.size.toByte()
        payload.copyInto(out, 8)
        return out
    }
}
