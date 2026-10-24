package com.airtone.protocol

import java.math.BigInteger
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * AirPlay 1's `et=1` encryption: each audio payload in AES-128-CBC, under a key
 * sent in ANNOUNCE wrapped with the AirPort Express RSA key.
 *
 * The chain restarts from the same IV every packet, and only whole blocks are
 * encrypted; a shorter tail goes in the clear, which is what receivers decrypt.
 * CBC is chained by hand over one ECB cipher set up once, so the audio thread
 * doesn't allocate.
 */
class RaopAes internal constructor(key: ByteArray, private val iv: ByteArray) {

    constructor(random: SecureRandom = SecureRandom()) : this(
        ByteArray(BLOCK_BYTES).also(random::nextBytes),
        ByteArray(BLOCK_BYTES).also(random::nextBytes),
    )

    private val aes = Cipher.getInstance("AES/ECB/NoPadding").apply {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
    }

    /** ANNOUNCE's key and IV lines, in unpadded base64 as iTunes sends them. */
    val sdpAttributes: List<String> = listOf(
        "rsaaeskey:${base64(wrapKey(key))}",
        "aesiv:${base64(iv)}",
    )

    /** Encrypts [length] bytes at [offset] in place. */
    fun encrypt(buffer: ByteArray, offset: Int, length: Int) {
        val end = offset + length - length % BLOCK_BYTES
        var block = offset
        while (block < end) {
            for (i in 0 until BLOCK_BYTES) {
                val chain = if (block == offset) iv[i] else buffer[block - BLOCK_BYTES + i]
                buffer[block + i] = (buffer[block + i].toInt() xor chain.toInt()).toByte()
            }
            aes.update(buffer, block, BLOCK_BYTES, buffer, block)
            block += BLOCK_BYTES
        }
    }

    private companion object {
        const val BLOCK_BYTES = 16

        /**
         * The public half of the AirPort Express key, which every `et=1`
         * receiver holds the private half of. Derived from the one
         * shairport-sync ships (common.c); the exponent is 65537.
         */
        const val AIRPORT_MODULUS =
            "59dE8qLieItsH1WgjrcFRKj6eUWqi+bGLOX1HL3U3GhC/j0Qg90u3sG/1CUtwC5vOYvfDmFI6oSFXi5ELabWJmT2dKHz" +
                "BJKa3k9ok+8t9ucRqMd6DZHJ2YCCLlDRKSKv6kDqnw4UwPdpOMXziC/AMj3Z/lUVX1G7WSHCAWKf1zNS1eLvqr+b" +
                "oEjXuBOitnZ/bDzPHrTOZz0Dew0uowxf/+sG+NCK3eQJVxqcaJ/vEHKIVd2M+5qL71yJQ+87X6oV3eaYvt3zWZYD" +
                "6z5vYTcrtij2VZ9Zmni/UAaHqn9JdsBWLUEpVviYnhimNVvYFZeCXg/IdTQ+x4IRdiXNv5hEew=="

        fun wrapKey(key: ByteArray): ByteArray {
            val publicKey = KeyFactory.getInstance("RSA").generatePublic(
                RSAPublicKeySpec(BigInteger(1, Base64.getDecoder().decode(AIRPORT_MODULUS)), BigInteger.valueOf(65_537)),
            )
            return Cipher.getInstance("RSA/ECB/OAEPWithSHA-1AndMGF1Padding")
                .apply { init(Cipher.ENCRYPT_MODE, publicKey) }
                .doFinal(key)
        }

        fun base64(bytes: ByteArray): String = Base64.getEncoder().withoutPadding().encodeToString(bytes)
    }
}
