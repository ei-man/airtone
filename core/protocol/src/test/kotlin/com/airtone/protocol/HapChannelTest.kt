package com.airtone.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest

class HapChannelTest {

    private val key = ByteArray(32) { it.toByte() }
    private val message = ByteArray(2500) { (it * 31).toByte() }

    @Test
    fun `frames exactly as pyatv's HAPSession does`() {
        val wire = ByteArrayOutputStream()
        HapOutputStream(wire, key).apply { write(message); flush() }
        val bytes = wire.toByteArray()
        assertEquals(2554, bytes.size)
        assertEquals(
            "c17de372ccda2c096294a6dfcaad3ca6474282e6562897105aca87f4c20b828b",
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) },
        )
    }

    @Test
    fun `reads back what it wrote, across frames and short reads`() {
        val wire = ByteArrayOutputStream()
        val out = HapOutputStream(wire, key)
        out.write(message, 0, 100); out.flush()
        out.write(message, 100, message.size - 100); out.flush()

        // Deliver the ciphertext a few bytes at a time, as a socket may.
        val trickle = object : InputStream() {
            val src = ByteArrayInputStream(wire.toByteArray())
            override fun read() = src.read()
            override fun read(b: ByteArray, off: Int, len: Int) = src.read(b, off, minOf(len, 7))
        }
        val input = HapInputStream(trickle, key)
        val back = ByteArray(message.size)
        var got = 0
        while (got < back.size) got += input.read(back, got, back.size - got)
        assertArrayEquals(message, back)
        assertEquals(-1, input.read())
    }
}
