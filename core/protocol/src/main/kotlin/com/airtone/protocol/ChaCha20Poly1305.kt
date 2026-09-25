package com.airtone.protocol

/**
 * ChaCha20-Poly1305 AEAD (RFC 8439), for AirPlay 2's control channel and audio.
 *
 * Written out rather than taken from JCA: the provider name differs between
 * Android ("ChaCha20/Poly1305/NoPadding") and the JDK ("ChaCha20-Poly1305"),
 * and every JCA init allocates, which the audio path must not do at 125
 * packets/s. Not thread-safe; one instance per thread that uses it.
 */
class ChaCha20Poly1305(key: ByteArray) {

    init {
        require(key.size == KEY_BYTES) { "key must be $KEY_BYTES bytes" }
    }

    private val keyWords = IntArray(8) { le32(key, it * 4) }
    private val state = IntArray(16)
    private val working = IntArray(16)
    private val keystream = ByteArray(64)
    private val poly = Poly1305()

    /**
     * Encrypts [length] bytes of [input] at [inputOffset] into [output] at
     * [outputOffset], followed by the 16-byte tag. Returns bytes written.
     * Input and output may be the same array at the same offset.
     */
    fun seal(
        nonce: ByteArray,
        aad: ByteArray, aadOffset: Int, aadLength: Int,
        input: ByteArray, inputOffset: Int, length: Int,
        output: ByteArray, outputOffset: Int,
    ): Int {
        startPoly(nonce)
        xorKeystream(nonce, input, inputOffset, length, output, outputOffset)
        authenticate(aad, aadOffset, aadLength, output, outputOffset, length)
        poly.finish(output, outputOffset + length)
        return length + TAG_BYTES
    }

    /**
     * Verifies and decrypts [length] bytes of ciphertext plus the tag that
     * follows it. Returns the plaintext length, or -1 if the tag is wrong, in
     * which case nothing has been written to [output].
     */
    fun open(
        nonce: ByteArray,
        aad: ByteArray, aadOffset: Int, aadLength: Int,
        input: ByteArray, inputOffset: Int, length: Int,
        output: ByteArray, outputOffset: Int,
    ): Int {
        startPoly(nonce)
        authenticate(aad, aadOffset, aadLength, input, inputOffset, length)
        poly.finish(keystream, 0)
        var diff = 0
        for (i in 0 until TAG_BYTES) diff = diff or (keystream[i].toInt() xor input[inputOffset + length + i].toInt())
        if (diff != 0) return -1
        xorKeystream(nonce, input, inputOffset, length, output, outputOffset)
        return length
    }

    private fun startPoly(nonce: ByteArray) {
        require(nonce.size == NONCE_BYTES) { "nonce must be $NONCE_BYTES bytes" }
        block(nonce, 0)
        poly.init(keystream)
    }

    private fun authenticate(aad: ByteArray, aadOffset: Int, aadLength: Int, ct: ByteArray, ctOffset: Int, ctLength: Int) {
        poly.update(aad, aadOffset, aadLength)
        poly.pad16()
        poly.update(ct, ctOffset, ctLength)
        poly.pad16()
        poly.lengths(aadLength.toLong(), ctLength.toLong())
    }

    private fun xorKeystream(nonce: ByteArray, input: ByteArray, inOff: Int, length: Int, output: ByteArray, outOff: Int) {
        var done = 0
        var counter = 1
        while (done < length) {
            block(nonce, counter++)
            val n = minOf(64, length - done)
            for (i in 0 until n) {
                output[outOff + done + i] = (input[inOff + done + i].toInt() xor keystream[i].toInt()).toByte()
            }
            done += n
        }
    }

    /** One 64-byte ChaCha20 block into [keystream]. */
    private fun block(nonce: ByteArray, counter: Int) {
        state[0] = 0x61707865; state[1] = 0x3320646e; state[2] = 0x79622d32; state[3] = 0x6b206574
        for (i in 0 until 8) state[4 + i] = keyWords[i]
        state[12] = counter
        state[13] = le32(nonce, 0); state[14] = le32(nonce, 4); state[15] = le32(nonce, 8)
        state.copyInto(working)
        repeat(10) {
            quarter(0, 4, 8, 12); quarter(1, 5, 9, 13); quarter(2, 6, 10, 14); quarter(3, 7, 11, 15)
            quarter(0, 5, 10, 15); quarter(1, 6, 11, 12); quarter(2, 7, 8, 13); quarter(3, 4, 9, 14)
        }
        for (i in 0 until 16) {
            val v = working[i] + state[i]
            keystream[i * 4] = v.toByte()
            keystream[i * 4 + 1] = (v ushr 8).toByte()
            keystream[i * 4 + 2] = (v ushr 16).toByte()
            keystream[i * 4 + 3] = (v ushr 24).toByte()
        }
    }

    private fun quarter(a: Int, b: Int, c: Int, d: Int) {
        val x = working
        x[a] += x[b]; x[d] = (x[d] xor x[a]).rotateLeft(16)
        x[c] += x[d]; x[b] = (x[b] xor x[c]).rotateLeft(12)
        x[a] += x[b]; x[d] = (x[d] xor x[a]).rotateLeft(8)
        x[c] += x[d]; x[b] = (x[b] xor x[c]).rotateLeft(7)
    }

    /** Poly1305 in 26-bit limbs (the "donna" layout), so every product fits a Long. */
    private class Poly1305 {
        private var r0 = 0L; private var r1 = 0L; private var r2 = 0L; private var r3 = 0L; private var r4 = 0L
        private var h0 = 0L; private var h1 = 0L; private var h2 = 0L; private var h3 = 0L; private var h4 = 0L
        private var pad0 = 0L; private var pad1 = 0L; private var pad2 = 0L; private var pad3 = 0L
        private val buffer = ByteArray(16)
        private var buffered = 0

        fun init(key: ByteArray) {
            r0 = u32(key, 0) and 0x3ffffff
            r1 = (u32(key, 3) ushr 2) and 0x3ffff03
            r2 = (u32(key, 6) ushr 4) and 0x3ffc0ff
            r3 = (u32(key, 9) ushr 6) and 0x3f03fff
            r4 = (u32(key, 12) ushr 8) and 0x00fffff
            pad0 = u32(key, 16); pad1 = u32(key, 20); pad2 = u32(key, 24); pad3 = u32(key, 28)
            h0 = 0; h1 = 0; h2 = 0; h3 = 0; h4 = 0
            buffered = 0
        }

        fun update(data: ByteArray, offset: Int, length: Int) {
            var i = 0
            while (i < length) {
                buffer[buffered++] = data[offset + i++]
                if (buffered == 16) {
                    blockOf(buffer, 1L shl 24)
                    buffered = 0
                }
            }
        }

        /** Zero-pads what is buffered to a whole block, as the AEAD construction requires. */
        fun pad16() {
            if (buffered == 0) return
            buffer.fill(0, buffered, 16)
            blockOf(buffer, 1L shl 24)
            buffered = 0
        }

        fun lengths(aadLength: Long, ctLength: Long) {
            for (i in 0 until 8) buffer[i] = (aadLength ushr (8 * i)).toByte()
            for (i in 0 until 8) buffer[8 + i] = (ctLength ushr (8 * i)).toByte()
            blockOf(buffer, 1L shl 24)
        }

        private fun blockOf(m: ByteArray, hibit: Long) {
            h0 += u32(m, 0) and 0x3ffffff
            h1 += (u32(m, 3) ushr 2) and 0x3ffffff
            h2 += (u32(m, 6) ushr 4) and 0x3ffffff
            h3 += (u32(m, 9) ushr 6) and 0x3ffffff
            h4 += (u32(m, 12) ushr 8) or hibit
            val s1 = r1 * 5; val s2 = r2 * 5; val s3 = r3 * 5; val s4 = r4 * 5
            val d0 = h0 * r0 + h1 * s4 + h2 * s3 + h3 * s2 + h4 * s1
            var d1 = h0 * r1 + h1 * r0 + h2 * s4 + h3 * s3 + h4 * s2
            var d2 = h0 * r2 + h1 * r1 + h2 * r0 + h3 * s4 + h4 * s3
            var d3 = h0 * r3 + h1 * r2 + h2 * r1 + h3 * r0 + h4 * s4
            var d4 = h0 * r4 + h1 * r3 + h2 * r2 + h3 * r1 + h4 * r0
            var c = d0 ushr 26; h0 = d0 and 0x3ffffff
            d1 += c; c = d1 ushr 26; h1 = d1 and 0x3ffffff
            d2 += c; c = d2 ushr 26; h2 = d2 and 0x3ffffff
            d3 += c; c = d3 ushr 26; h3 = d3 and 0x3ffffff
            d4 += c; c = d4 ushr 26; h4 = d4 and 0x3ffffff
            h0 += c * 5; c = h0 ushr 26; h0 = h0 and 0x3ffffff
            h1 += c
        }

        fun finish(out: ByteArray, offset: Int) {
            var c = h1 ushr 26; h1 = h1 and 0x3ffffff
            h2 += c; c = h2 ushr 26; h2 = h2 and 0x3ffffff
            h3 += c; c = h3 ushr 26; h3 = h3 and 0x3ffffff
            h4 += c; c = h4 ushr 26; h4 = h4 and 0x3ffffff
            h0 += c * 5; c = h0 ushr 26; h0 = h0 and 0x3ffffff
            h1 += c

            var g0 = h0 + 5; c = g0 ushr 26; g0 = g0 and 0x3ffffff
            var g1 = h1 + c; c = g1 ushr 26; g1 = g1 and 0x3ffffff
            var g2 = h2 + c; c = g2 ushr 26; g2 = g2 and 0x3ffffff
            var g3 = h3 + c; c = g3 ushr 26; g3 = g3 and 0x3ffffff
            var g4 = h4 + c - (1L shl 26)

            // Keep h if h < p, otherwise h - p; decided without branching.
            var mask = (g4 ushr 63) - 1
            g0 = g0 and mask; g1 = g1 and mask; g2 = g2 and mask; g3 = g3 and mask; g4 = g4 and mask
            mask = mask.inv()
            h0 = (h0 and mask) or g0; h1 = (h1 and mask) or g1; h2 = (h2 and mask) or g2
            h3 = (h3 and mask) or g3; h4 = (h4 and mask) or g4

            val w0 = (h0 or (h1 shl 26)) and 0xffffffffL
            val w1 = ((h1 ushr 6) or (h2 shl 20)) and 0xffffffffL
            val w2 = ((h2 ushr 12) or (h3 shl 14)) and 0xffffffffL
            val w3 = ((h3 ushr 18) or (h4 shl 8)) and 0xffffffffL

            var f = w0 + pad0; putLe32(out, offset, f)
            f = w1 + pad1 + (f ushr 32); putLe32(out, offset + 4, f)
            f = w2 + pad2 + (f ushr 32); putLe32(out, offset + 8, f)
            f = w3 + pad3 + (f ushr 32); putLe32(out, offset + 12, f)
        }

        private fun u32(b: ByteArray, o: Int): Long = le32(b, o).toLong() and 0xffffffffL

        private fun putLe32(out: ByteArray, o: Int, v: Long) {
            out[o] = v.toByte(); out[o + 1] = (v ushr 8).toByte()
            out[o + 2] = (v ushr 16).toByte(); out[o + 3] = (v ushr 24).toByte()
        }
    }

    companion object {
        const val KEY_BYTES = 32
        const val NONCE_BYTES = 12
        const val TAG_BYTES = 16

        /**
         * AirPlay's nonce: four zero bytes, then a 64-bit little-endian counter.
         * Written into [nonce] so a caller on the audio path can reuse one array.
         */
        fun counterNonce(counter: Long, nonce: ByteArray) {
            for (i in 0 until 4) nonce[i] = 0
            for (i in 0 until 8) nonce[4 + i] = (counter ushr (8 * i)).toByte()
        }

        private fun le32(b: ByteArray, o: Int): Int =
            (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or
                ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)
    }
}
