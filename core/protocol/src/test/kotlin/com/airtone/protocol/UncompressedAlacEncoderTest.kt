package com.airtone.protocol

import org.junit.Assert.assertEquals
import org.junit.Test
import java.security.MessageDigest

class UncompressedAlacEncoderTest {
    @Test
    fun `packs a packet exactly as the Python packer that played through the Denon`() {
        val pcm = ShortArray(352 * 2) { if (it % 2 == 0) ((it / 2) * 37).toShort() else ((it / 2) * 91).toShort() }
        val out = ByteArray(2000)
        val n = UncompressedAlacEncoder().encode(pcm, 352, out)
        assertEquals(1412, n)
        assertEquals(
            "ee48b118f8e22fdf382f68c07315222e1d5175121a14192adf1986bc5add1ab0",
            MessageDigest.getInstance("SHA-256").digest(out.copyOf(n)).joinToString("") { "%02x".format(it) },
        )
    }
}
