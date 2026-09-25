package com.airtone.protocol

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread

/**
 * HomeKit's framing for an encrypted TCP stream, which AirPlay 2 puts its RTSP
 * under once pairing is done: frames of at most 1024 plaintext bytes, each a
 * two-byte little-endian length, the ciphertext and a 16-byte tag, with the
 * length as AAD and a per-direction counter as nonce.
 *
 * Buffers until [flush], so a request written as head then body goes out as
 * whole frames rather than one per write.
 */
class HapOutputStream(private val raw: OutputStream, key: ByteArray) : OutputStream() {
    private val cipher = ChaCha20Poly1305(key)
    private val nonce = ByteArray(ChaCha20Poly1305.NONCE_BYTES)
    private var counter = 0L
    private val pending = ByteArrayOutputStream()
    private val frame = ByteArray(2 + FRAME_BYTES + ChaCha20Poly1305.TAG_BYTES)

    override fun write(b: Int) = pending.write(b)

    override fun write(b: ByteArray, off: Int, len: Int) = pending.write(b, off, len)

    override fun flush() {
        val data = pending.toByteArray()
        pending.reset()
        var offset = 0
        while (offset < data.size) {
            val n = minOf(FRAME_BYTES, data.size - offset)
            frame[0] = n.toByte()
            frame[1] = (n ushr 8).toByte()
            ChaCha20Poly1305.counterNonce(counter++, nonce)
            cipher.seal(nonce, frame, 0, 2, data, offset, n, frame, 2)
            raw.write(frame, 0, 2 + n + ChaCha20Poly1305.TAG_BYTES)
            offset += n
        }
        raw.flush()
    }

    override fun close() = raw.close()

    companion object {
        const val FRAME_BYTES = 1024
    }
}

/**
 * The reading half of [HapOutputStream]'s framing. A frame read is resumable,
 * so a socket timeout mid-frame leaves the stream consistent rather than
 * starting the next read in the middle of ciphertext.
 */
class HapInputStream(private val raw: InputStream, key: ByteArray) : InputStream() {
    private val cipher = ChaCha20Poly1305(key)
    private val nonce = ByteArray(ChaCha20Poly1305.NONCE_BYTES)
    private var counter = 0L

    private val frame = ByteArray(2 + HapOutputStream.FRAME_BYTES + ChaCha20Poly1305.TAG_BYTES)
    private var frameFilled = 0

    private val plain = ByteArray(HapOutputStream.FRAME_BYTES)
    private var plainStart = 0
    private var plainEnd = 0

    override fun available(): Int = plainEnd - plainStart

    override fun read(): Int {
        if (!fill()) return -1
        return plain[plainStart++].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!fill()) return -1
        val n = minOf(len, plainEnd - plainStart)
        System.arraycopy(plain, plainStart, b, off, n)
        plainStart += n
        return n
    }

    /** True once plaintext is buffered; false at end of stream. */
    private fun fill(): Boolean {
        if (plainStart < plainEnd) return true
        while (frameFilled < 2) {
            val r = raw.read(frame, frameFilled, 2 - frameFilled)
            if (r < 0) return if (frameFilled == 0) false else throw EOFException("truncated frame")
            frameFilled += r
        }
        val length = (frame[0].toInt() and 0xff) or ((frame[1].toInt() and 0xff) shl 8)
        if (length > HapOutputStream.FRAME_BYTES) throw RaopProtocolException("encrypted frame of $length bytes")
        val total = 2 + length + ChaCha20Poly1305.TAG_BYTES
        while (frameFilled < total) {
            val r = raw.read(frame, frameFilled, total - frameFilled)
            if (r < 0) throw EOFException("truncated frame")
            frameFilled += r
        }
        frameFilled = 0
        ChaCha20Poly1305.counterNonce(counter++, nonce)
        val n = cipher.open(nonce, frame, 0, 2, frame, 2, length, plain, 0)
        if (n < 0) throw RaopProtocolException("encrypted frame failed authentication")
        plainStart = 0
        plainEnd = n
        return true
    }

    override fun close() = raw.close()
}

/**
 * AirPlay 2's event channel: a second encrypted connection the receiver opens a
 * port for in the first SETUP, on which *it* sends requests.
 *
 * Every request is answered 200 and otherwise ignored, which is what pyatv does
 * and what a Denon AVC-X3800H was measured to accept. It has to be connected
 * and answered all the same: it is part of the session the receiver set up.
 */
class AirPlay2EventChannel(
    host: String,
    port: Int,
    sharedSecret: ByteArray,
    private val log: (String) -> Unit,
    /** Each request's plist body, when it has one. Called on the channel's thread. */
    private val onEvent: (Map<String, Any?>) -> Unit = {},
) {
    private val socket = Socket()
    private val input: HapInputStream
    private val output: HapOutputStream
    @Volatile private var open = true

    init {
        socket.connect(InetSocketAddress(host, port), 5_000)
        socket.tcpNoDelay = true
        // Named from the receiver's side: it writes with the "Write" key, which
        // is therefore ours to read with, and reads what we write with its "Read".
        output = HapOutputStream(socket.getOutputStream(), Hkdf.sha512(sharedSecret, SALT, "Events-Read-Encryption-Key"))
        input = HapInputStream(socket.getInputStream(), Hkdf.sha512(sharedSecret, SALT, "Events-Write-Encryption-Key"))
        thread(name = "airplay2-events", isDaemon = true) { serve() }
    }

    private fun serve() {
        try {
            while (open) {
                val requestLine = readLine() ?: break
                if (requestLine.isEmpty()) continue
                val headers = LinkedHashMap<String, String>()
                while (true) {
                    val line = readLine() ?: return
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
                val length = headers["content-length"]?.toIntOrNull() ?: 0
                val body = ByteArray(length)
                var got = 0
                while (got < length) {
                    val r = input.read(body, got, length - got)
                    if (r < 0) return
                    got += r
                }
                // Rare (a handful per session), so worth seeing what they say.
                val plist = if (length > 8 && String(body, 0, 6, Charsets.US_ASCII) == "bplist") {
                    @Suppress("UNCHECKED_CAST")
                    runCatching { BinaryPlist.decode(body) as? Map<String, Any?> }.getOrNull()
                } else {
                    null
                }
                log("event: $requestLine ${plist?.toString()?.take(300) ?: "$length bytes"}")
                plist?.let { runCatching { onEvent(it) } }

                val protocol = requestLine.substringAfterLast(' ').ifBlank { "RTSP/1.0" }
                val reply = buildString {
                    append("$protocol 200 OK\r\n")
                    append("Content-Length: 0\r\n")
                    append("Audio-Latency: 0\r\n")
                    headers["server"]?.let { append("Server: $it\r\n") }
                    headers["cseq"]?.let { append("CSeq: $it\r\n") }
                    append("\r\n")
                }
                output.write(reply.toByteArray())
                output.flush()
            }
        } catch (e: Exception) {
            if (open) log("event channel closed: ${e.message}")
        }
    }

    private fun readLine(): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
        }
    }

    fun close() {
        open = false
        runCatching { socket.close() }
    }

    private companion object {
        const val SALT = "Events-Salt"
    }
}
