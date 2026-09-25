package com.airtone.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import java.security.MessageDigest
import org.junit.Test

class ChaCha20Poly1305Test {

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    @Test
    fun `matches the RFC 8439 AEAD vector`() {
        val key = ByteArray(32) { (0x80 + it).toByte() }
        val nonce = hex("070000004041424344454647")
        val aad = hex("50515253c0c1c2c3c4c5c6c7")
        val pt = ("Ladies and Gentlemen of the class of '99: If I could offer you only one tip " +
            "for the future, sunscreen would be it.").toByteArray()
        val out = ByteArray(pt.size + 16)
        ChaCha20Poly1305(key).seal(nonce, aad, 0, aad.size, pt, 0, pt.size, out, 0)
        assertEquals(
            "d31a8d34648e60db7b86afbc53ef7ec2a4aded51296e08fea9e2b5a736ee62d63dbea45e8ca9671282fafb69da92728b" +
                "1a71de0a9e060b2905d6a5b67ecd3b3692ddbd7f2d778b8c9803aee328091b58fab324e4fad675945585808b4831d7" +
                "bc3ff4def08e4b7a9de576d26586cec64b61161ae10b594f09e26a7e902ecbd0600691",
            out.hex(),
        )
    }

    @Test
    fun `matches a reference implementation on an audio-sized packet with a counter nonce`() {
        val key = ByteArray(32) { it.toByte() }
        val nonce = ByteArray(12).also { ChaCha20Poly1305.counterNonce(5, it) }
        val aad = ByteArray(8) { it.toByte() }
        val pt = ByteArray(1408) { (it * 7).toByte() }
        val out = ByteArray(pt.size + 16)
        ChaCha20Poly1305(key).seal(nonce, aad, 0, 8, pt, 0, pt.size, out, 0)
        // From Python `cryptography`'s ChaCha20Poly1305 on the same inputs.
        assertEquals(
            "4a2d352ca12927fe0265f478f1fb418ddb92fb1582cf430a02fc9aaaf3fc52e4",
            MessageDigest.getInstance("SHA-256").digest(out).hex(),
        )
    }

    @Test
    fun `opens what it sealed, in place, and rejects a flipped bit`() {
        val cipher = ChaCha20Poly1305(ByteArray(32) { 3 })
        val nonce = ByteArray(12).also { ChaCha20Poly1305.counterNonce(1, it) }
        val aad = byteArrayOf(1, 2)
        val message = ByteArray(1000) { (it * 13).toByte() }
        val buffer = message.copyOf(1016)
        cipher.seal(nonce, aad, 0, 2, buffer, 0, 1000, buffer, 0)

        val plain = ByteArray(1000)
        assertEquals(1000, cipher.open(nonce, aad, 0, 2, buffer, 0, 1000, plain, 0))
        assertArrayEquals(message, plain)

        buffer[10] = (buffer[10].toInt() xor 1).toByte()
        assertEquals(-1, cipher.open(nonce, aad, 0, 2, buffer, 0, 1000, plain, 0))
    }
}
