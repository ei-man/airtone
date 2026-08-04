package com.airtone.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A Sonos stays silent until it receives metadata, so a malformed blob costs
 * all audio, not just the track title.
 */
class DmapMetadataTest {

    private fun ByteArray.tagAt(i: Int) = String(copyOfRange(i, i + 4), Charsets.US_ASCII)

    private fun ByteArray.lengthAt(i: Int): Int =
        ((this[i].toInt() and 0xFF) shl 24) or ((this[i + 1].toInt() and 0xFF) shl 16) or
            ((this[i + 2].toInt() and 0xFF) shl 8) or (this[i + 3].toInt() and 0xFF)

    @Test
    fun wrapsItemsInAnMlitContainer() {
        val encoded = DmapMetadata.encode("Song", "Artist", "Album")

        assertEquals("mlit", encoded.tagAt(0))
        // Container length must cover exactly the payload that follows it.
        assertEquals(encoded.size - 8, encoded.lengthAt(4))
    }

    @Test
    fun encodesEachFieldWithItsTag() {
        val encoded = DmapMetadata.encode("Song", "Artist", "Album")

        assertEquals("minm", encoded.tagAt(8))
        assertEquals(4, encoded.lengthAt(12))
        assertEquals("Song", String(encoded.copyOfRange(16, 20), Charsets.UTF_8))

        assertEquals("asar", encoded.tagAt(20))
        assertEquals(6, encoded.lengthAt(24))
        assertEquals("Artist", String(encoded.copyOfRange(28, 34), Charsets.UTF_8))

        assertEquals("asal", encoded.tagAt(34))
        assertEquals(5, encoded.lengthAt(38))
    }

    @Test
    fun omitsAbsentFields() {
        val encoded = DmapMetadata.encode("Song", null, null)
        assertEquals("mlit", encoded.tagAt(0))
        assertEquals("minm", encoded.tagAt(8))
        assertEquals(8 + 8 + 4, encoded.size)
    }

    /** Lengths are byte counts, not character counts. */
    @Test
    fun usesByteLengthForMultiByteText() {
        val encoded = DmapMetadata.encode("é", null, null)
        assertEquals(2, encoded.lengthAt(12))
    }

    @Test
    fun encodesEmptyMetadataAsEmptyContainer() {
        val encoded = DmapMetadata.encode(null, null, null)
        assertEquals(8, encoded.size)
        assertEquals(0, encoded.lengthAt(4))
    }
}
