package com.airtone.protocol

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** HKDF-SHA512 (RFC 5869), as HomeKit pairing derives every session key. */
object Hkdf {
    fun sha512(ikm: ByteArray, salt: String, info: String, length: Int = 32): ByteArray {
        val prk = hmac(salt.toByteArray(), ikm)
        val out = ByteArrayOutputStream()
        var previous = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            previous = hmac(prk, previous + info.toByteArray() + byteArrayOf(counter++.toByte()))
            out.write(previous)
        }
        return out.toByteArray().copyOf(length)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA512").run {
            // An empty salt is legal HKDF but not a legal JCA key.
            init(SecretKeySpec(if (key.isEmpty()) ByteArray(64) else key, "HmacSHA512"))
            doFinal(data)
        }
}

/**
 * TLV8, HomeKit's pairing encoding: type, length, value, with any value over
 * 255 bytes split into consecutive items of the same type.
 */
object Tlv8 {
    const val METHOD = 0x00
    const val SALT = 0x02
    const val PUBLIC_KEY = 0x03
    const val PROOF = 0x04
    const val STATE = 0x06
    const val ERROR = 0x07
    const val FLAGS = 0x13

    fun encode(vararg items: Pair<Int, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((type, value) in items) {
            var offset = 0
            do {
                val chunk = minOf(255, value.size - offset)
                out.write(type)
                out.write(chunk)
                out.write(value, offset, chunk)
                offset += chunk
            } while (offset < value.size)
        }
        return out.toByteArray()
    }

    fun decode(data: ByteArray): Map<Int, ByteArray> {
        val out = LinkedHashMap<Int, ByteArray>()
        var i = 0
        var lastType = -1
        while (i + 2 <= data.size) {
            val type = data[i].toInt() and 0xff
            val length = data[i + 1].toInt() and 0xff
            require(i + 2 + length <= data.size) { "truncated TLV8" }
            val value = data.copyOfRange(i + 2, i + 2 + length)
            out[type] = if (type == lastType) out.getValue(type) + value else value
            lastType = type
            i += 2 + length
        }
        return out
    }
}

/**
 * The client half of SRP-6a as HomeKit uses it: the RFC 5054 3072-bit group,
 * SHA-512, username "Pair-Setup".
 *
 * Byte encodings follow srptools, as pyatv does: integers hashed minimal
 * big-endian, except A and B in `u` and g in `k`, padded to the modulus. These
 * differ only with a leading zero byte, so A avoids one and failures retry.
 */
class SrpClient(
    private val password: String,
    private val username: String = "Pair-Setup",
    random: SecureRandom = SecureRandom(),
    /** Tests only: a fixed private key, so vectors can be reproduced. */
    fixedPrivateKey: ByteArray? = null,
) {
    private val a: BigInteger
    val publicKey: ByteArray

    init {
        var candidate: BigInteger
        var pub: BigInteger
        do {
            candidate = fixedPrivateKey?.let { BigInteger(1, it) } ?: BigInteger(256, random)
            pub = G.modPow(candidate, N)
        } while (fixedPrivateKey == null && minimal(pub).size != PAD)
        a = candidate
        publicKey = minimal(pub)
    }

    /** K, the shared secret; set by [process]. */
    lateinit var sessionKey: ByteArray
        private set

    /** M1, sent to the receiver as proof; set by [process]. */
    lateinit var proof: ByteArray
        private set

    private lateinit var expectedServerProof: ByteArray

    fun process(salt: ByteArray, serverPublic: ByteArray) {
        val bigB = BigInteger(1, serverPublic)
        // RFC 5054 §2.5.4: B mod N == 0 collapses the shared secret to zero; > PAD bytes would underflow pad().
        require(minimal(bigB).size <= PAD && bigB.mod(N) != BigInteger.ZERO) {
            "receiver sent an invalid SRP public key"
        }
        val bigA = BigInteger(1, publicKey)
        val s = BigInteger(1, salt)

        val k = int(sha(minimal(N), pad(G)))
        val u = int(sha(pad(bigA), pad(bigB)))
        val x = int(sha(minimal(s), sha("$username:$password".toByteArray())))
        val base = bigB.subtract(k.multiply(G.modPow(x, N))).mod(N)
        val secret = base.modPow(a.add(u.multiply(x)), N)

        sessionKey = sha(minimal(secret))
        val hNxorHg = int(sha(minimal(N))).xor(int(sha(minimal(G))))
        proof = sha(
            minimal(hNxorHg), minimal(int(sha(username.toByteArray()))),
            minimal(s), minimal(bigA), minimal(bigB), sessionKey,
        )
        expectedServerProof = sha(minimal(bigA), proof, sessionKey)
    }

    fun verifyServerProof(serverProof: ByteArray): Boolean =
        MessageDigest.isEqual(serverProof, expectedServerProof)

    private companion object {
        val N = BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74" +
                "020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437" +
                "4FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
                "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF05" +
                "98DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB" +
                "9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
                "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF695581718" +
                "3995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33" +
                "A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7" +
                "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864" +
                "D87602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E2" +
                "08E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF",
            16,
        )
        val G: BigInteger = BigInteger.valueOf(5)
        const val PAD = 384

        fun sha(vararg parts: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-512").run {
                parts.forEach { update(it) }
                digest()
            }

        fun int(bytes: ByteArray) = BigInteger(1, bytes)

        fun minimal(v: BigInteger): ByteArray {
            val raw = v.toByteArray()
            return if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
        }

        fun pad(v: BigInteger): ByteArray {
            val m = minimal(v)
            return ByteArray(PAD - m.size) + m
        }
    }
}
