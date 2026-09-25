package com.airtone.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class BinaryPlistTest {

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** Python `plistlib.dumps(..., fmt=FMT_BINARY)` of a SETUP-shaped body. */
    private val fromPython = hex(
        "62706c6973743030d701020304050607081c1d1e1f20215773747265616d73546e616d6555726174696f54666c61675375" +
            "6e6955656d70747953617272a109d90a0b0c0d0e0f101112131415161718191a1b54747970655263745b617564696f46" +
            "6f726d61745373686b5769734d656469615273725a6c6174656e63794d6178536e6567536269671060100212000400004f" +
            "1020000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f0911ac44120001588813ffffffff" +
            "ffffffff13000001000000000057416972546f6e65233ff80000000000000869004b00ef0074006300680065006e0020" +
            "2713d0a322232410015178a11708171f242a2f33393d3f52575a666a72758084888a8c91b4b5b8bdc6cfd7e0e1f4f5f9" +
            "fbfd00000000000001010000000000000025000000000000000000000000000000ff",
    )

    @Test
    fun `decodes what Python writes`() {
        val root = BinaryPlist.decode(fromPython) as Map<*, *>
        val stream = (root["streams"] as List<*>)[0] as Map<*, *>
        assertEquals(96L, stream["type"])
        assertEquals(0x40000L, stream["audioFormat"])
        assertEquals(88200L, stream["latencyMax"])
        assertEquals(-1L, stream["neg"])
        assertEquals(1L shl 40, stream["big"])
        assertEquals(true, stream["isMedia"])
        assertArrayEquals(ByteArray(32) { it.toByte() }, stream["shk"] as ByteArray)
        assertEquals("AirTone", root["name"])
        assertEquals(1.5, root["ratio"])
        assertEquals(false, root["flag"])
        assertEquals("Kïtchen ✓", root["uni"])
        assertEquals(emptyMap<String, Any>(), root["empty"])
        assertEquals(listOf(1L, "x", listOf(true)), root["arr"])
    }

    @Test
    fun `round-trips nested containers`() {
        val value = mapOf(
            "streams" to listOf(mapOf("type" to 96, "shk" to ByteArray(32) { 7 }, "ct" to 2)),
            "nested" to mapOf("a" to listOf(1, 2, mapOf("deep" to "yes")), "b" to false),
            "long string over fifteen chars" to "x".repeat(300),
            "uni" to "Kïtchen",
        )
        val back = BinaryPlist.decode(BinaryPlist.encode(value)) as Map<*, *>
        val stream = (back["streams"] as List<*>)[0] as Map<*, *>
        assertEquals(96L, stream["type"])
        assertArrayEquals(ByteArray(32) { 7 }, stream["shk"] as ByteArray)
        assertEquals(mapOf("a" to listOf(1L, 2L, mapOf("deep" to "yes")), "b" to false), back["nested"])
        assertEquals("x".repeat(300), back["long string over fifteen chars"])
        assertEquals("Kïtchen", back["uni"])
    }

    @Test
    fun `uses two-byte refs once there are more than 255 objects`() {
        val value = (0 until 300).map { "item$it" }
        assertEquals(value, BinaryPlist.decode(BinaryPlist.encode(value)))
    }
}
