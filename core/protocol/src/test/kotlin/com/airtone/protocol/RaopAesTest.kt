package com.airtone.protocol

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** [RaopAes] against the JDK's own AES-CBC, which is what receivers decrypt with. */
class RaopAesTest {

    private val key = ByteArray(16) { it.toByte() }
    private val iv = ByteArray(16) { (0xA0 + it).toByte() }

    @Test
    fun encryptsWholeBlocksAndLeavesTheTailInTheClear() {
        val payload = ByteArray(37) { (it * 7).toByte() }
        val packet = ByteArray(12) + payload
        RaopAes(key, iv).encrypt(packet, 12, payload.size)

        // Not in `apply`: inside it, `iv` would be the Cipher's own, still null.
        val cbc = Cipher.getInstance("AES/CBC/NoPadding")
        cbc.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val decrypted = cbc.doFinal(packet, 12, 32)
        assertArrayEquals(payload.copyOfRange(0, 32), decrypted)
        assertArrayEquals(payload.copyOfRange(32, 37), packet.copyOfRange(44, 49))
        assertArrayEquals("header untouched", ByteArray(12), packet.copyOfRange(0, 12))
    }

    /** Receivers restart from the announced IV for each packet. */
    @Test
    fun everyPacketStartsFromTheSameIv() {
        val aes = RaopAes(key, iv)
        val first = ByteArray(48) { it.toByte() }.also { aes.encrypt(it, 0, it.size) }
        val second = ByteArray(48) { it.toByte() }.also { aes.encrypt(it, 0, it.size) }
        assertArrayEquals(first, second)
    }

    @Test
    fun announcesAWrappedKeyAndTheIv() {
        val (keyLine, ivLine) = RaopAes(key, iv).sdpAttributes
        // 2048-bit RSA: the wrapped key is the modulus's size.
        assertEquals(256, Base64.getDecoder().decode(keyLine.removePrefix("rsaaeskey:")).size)
        assertArrayEquals(iv, Base64.getDecoder().decode(ivLine.removePrefix("aesiv:")))
    }
}
