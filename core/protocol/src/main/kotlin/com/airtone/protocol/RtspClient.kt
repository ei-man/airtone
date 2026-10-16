package com.airtone.protocol

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.random.Random

/** A receiver refused the session because another sender already holds it. */
class ReceiverBusyException : Exception("Receiver is already streaming from another device")

/** The receiver requires a password, or the one supplied was rejected. */
class AuthenticationException(message: String) : Exception(message)

/** Any other protocol-level failure. */
class RaopProtocolException(message: String) : Exception(message)

/**
 * The TCP connection to the receiver could not be established at all -- it
 * refused, or did not answer within the connect timeout.
 *
 * Distinct from every other handshake failure because it happened before a
 * byte of RTSP was exchanged, so it says nothing about the codec being tried.
 * The negotiation loop must not spend a codec candidate on it: no codec can
 * fare better when there is no connection to carry it. See
 * `RaopSession.negotiate`.
 */
class ReceiverUnreachableException(receiverName: String, cause: Throwable) :
    Exception("Could not connect to $receiverName", cause)

/**
 * The receiver went completely silent — no RTSP reply, no clock query, no
 * resend request — for long enough to call the link dead.
 *
 * Distinct from a plain timeout because it is a judgement rather than a socket
 * error, and because the service treats it specially: a receiver that keeps
 * earning it is one reconnecting cannot help. See `RaopSession.startKeepAlive`.
 */
class ControlChannelSilentException(receiverName: String) :
    Exception("$receiverName stopped responding on every channel")

/**
 * The receiver closed or reset the control connection mid-stream. Final, unlike
 * silence, but counted by the same flapping guard as [ControlChannelSilentException].
 */
class ControlChannelClosedException(receiverName: String, cause: Throwable) :
    Exception("$receiverName closed the control connection", cause)

/** Ports the receiver told us to send to. */
data class ServerPorts(val audio: Int, val control: Int, val timing: Int)

/** One parsed RTSP reply. */
data class RtspResponse(
    val status: Int,
    val reason: String,
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    fun header(name: String): String? = headers[name.lowercase()]
}

/**
 * Blocking RTSP control connection to a RAOP receiver.
 *
 * RTSP is HTTP-shaped but not HTTP, so it is spoken directly over a socket
 * rather than through an HTTP client. Every call blocks; the session runs it on
 * its own thread.
 */
class RtspClient(
    private val host: String,
    private val port: Int,
    private val password: String? = null,
    private val log: (String) -> Unit = {},
    private val userAgent: String = USER_AGENT,
) : Closeable {

    private lateinit var socket: Socket
    private lateinit var input: BufferedInputStream
    private lateinit var output: OutputStream

    /**
     * Names the session by our address rather than the receiver's. AirPlay 2
     * senders do; AirPlay 1 must not (see [announceUrl]).
     */
    var addressSessionBySender = false

    /** The receiver closed or reset this connection; unlike a timeout, nothing on it can succeed again. */
    @Volatile var closedByReceiver = false
        private set

    private var cSeq = 0
    private var session: String? = null
    private var authorization: String? = null

    /** Our address on the interface that reaches the receiver; used in SDP. */
    lateinit var localAddress: String
        private set

    private val clientInstance = randomHex(16)
    private val activeRemote = Random.nextInt(Int.MAX_VALUE).toString()
    private val sessionId = Random.nextInt(Int.MAX_VALUE).toString()

    /**
     * The session resource, addressed by the *receiver's* IP rather than ours.
     * Sonos accepts ANNOUNCE either way but silently ignores SETUP when the
     * URL names the sender, which presents as a read timeout with no reply.
     */
    private val announceUrl: String
        get() = "rtsp://${if (addressSessionBySender) localAddress else host}/$sessionId"

    fun connect(connectTimeoutMillis: Int = 5_000, readTimeoutMillis: Int = 10_000) {
        // Deliberately not `Socket().apply { ... }`: inside that scope `port`
        // resolves to Socket.getPort(), which is 0 until the socket connects,
        // so the receiver's port would be silently replaced by 0.
        val newSocket = Socket()
        newSocket.tcpNoDelay = true
        log("RTSP connecting to $host:$port")
        newSocket.connect(InetSocketAddress(host, port), connectTimeoutMillis)
        newSocket.soTimeout = readTimeoutMillis
        socket = newSocket
        localAddress = socket.localAddress.hostAddress
            ?: throw RaopProtocolException("Could not determine local address")
        input = BufferedInputStream(socket.getInputStream())
        output = socket.getOutputStream()
        log("RTSP connected to $host:$port from $localAddress")
    }

    /**
     * Opening handshake. The Apple-Challenge response is not verified: it
     * authenticates the *receiver* to Apple clients, which is not something we
     * need, and no receiver requires us to check it.
     */
    fun options() {
        val challenge = ByteArray(16).also { SecureRandom().nextBytes(it) }
        request(
            method = "OPTIONS",
            uri = "*",
            headers = mapOf("Apple-Challenge" to base64(challenge)),
        )
    }

    /**
     * Required before ANNOUNCE by receivers advertising encryption type 4
     * (MFi-SAP) — which includes Sonos and Denon. Without it they answer
     * ANNOUNCE with 403 Forbidden.
     *
     * The body is a one-byte version marker followed by a 32-byte X25519
     * public key. We never use the resulting shared secret (the stream itself
     * is unencrypted, `et=0`), and every 32-byte string is a valid X25519
     * u-coordinate, so a random key is both sufficient and correct here. That
     * avoids depending on "XDH" being available in the platform provider.
     */
    fun authSetup() {
        val publicKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val body = ByteArray(33)
        body[0] = 0x01
        publicKey.copyInto(body, 1)
        request(
            method = "POST",
            uri = "/auth-setup",
            headers = mapOf("Content-Type" to "application/octet-stream"),
            body = body,
        )
    }

    fun announce(sdp: String) {
        request(
            method = "ANNOUNCE",
            uri = announceUrl,
            headers = mapOf("Content-Type" to "application/sdp"),
            body = sdp.toByteArray(Charsets.UTF_8),
        )
    }

    fun setup(controlPort: Int, timingPort: Int): ServerPorts {
        val response = request(
            method = "SETUP",
            uri = announceUrl,
            headers = mapOf(
                "Transport" to "RTP/AVP/UDP;unicast;interleaved=0-1;mode=record;" +
                    "control_port=$controlPort;timing_port=$timingPort",
            ),
        )

        session = response.header("Session")?.substringBefore(';')
            ?: throw RaopProtocolException("SETUP returned no Session header")

        val transport = response.header("Transport")
            ?: throw RaopProtocolException("SETUP returned no Transport header")

        fun portOf(key: String): Int? = transport.split(';')
            .firstOrNull { it.startsWith("$key=") }
            ?.substringAfter('=')
            ?.trim()
            ?.toIntOrNull()

        // Receivers may omit control/timing ports; they then reuse the audio
        // port, which is what the AirPort Express did.
        val audio = portOf("server_port")
            ?: throw RaopProtocolException("SETUP returned no server_port")

        return ServerPorts(
            audio = audio,
            control = portOf("control_port") ?: audio,
            timing = portOf("timing_port") ?: audio,
        )
    }

    /**
     * Starts the stream. Returns the receiver's stated buffer depth in frames,
     * or **null when it does not state one** — which both target receivers do.
     *
     * Null and a number are genuinely different answers: one is the receiver
     * telling us what it holds, the other is us having to choose. Collapsing
     * them into a default here would present our own guess as the receiver's
     * word. See [com.airtone.model.BufferDepth].
     */
    fun record(initialSequence: Int, initialTimestamp: Int): Int? {
        val response = request(
            method = "RECORD",
            uri = announceUrl,
            headers = mapOf(
                "Range" to "npt=0-",
                // RTP timestamps are unsigned 32-bit. Kotlin's Int is signed,
                // so anchoring to a wall clock easily produces a negative
                // value; printing that would put "rtptime=-123..." on the wire.
                "RTP-Info" to "seq=$initialSequence;rtptime=${initialTimestamp.toUInt()}",
            ),
        )
        return response.header("Audio-Latency")?.trim()?.toIntOrNull()
    }

    /** Volume in AirPlay's dB scale: -144 is mute, -30..0 is the usable range. */
    fun setVolume(decibels: Float) {
        // Six decimals, matching what iTunes and every sender modelled on it
        // sends; some receivers are fussy about the format.
        setParameter("volume: %.6f\r\n".format(decibels).toByteArray(), "text/parameters")
    }

    /**
     * Reads the receiver's current volume in dB, or null if it declines to say.
     *
     * Receivers can be adjusted from their own controls or another app, so the
     * in-app slider has to read the real value rather than assume the last one
     * we sent is still in force.
     */
    fun getVolume(): Float? {
        val response = request(
            method = "GET_PARAMETER",
            uri = announceUrl,
            headers = mapOf("Content-Type" to "text/parameters"),
            body = "volume\r\n".toByteArray(),
        )
        return parseVolumeParameter(response.body.toString(Charsets.UTF_8))
    }

    /**
     * Playback position, as start/current/end in RTP timestamp units.
     *
     * Real senders send this immediately after RECORD, before any metadata or
     * volume. Receivers use it to decide there is something to play at all, so
     * omitting it can leave a receiver accepting the stream and staying silent.
     */
    fun setProgress(start: Int, current: Int, end: Int) {
        setParameter(
            "progress: ${start.toUInt()}/${current.toUInt()}/${end.toUInt()}\r\n".toByteArray(),
            "text/parameters",
        )
    }

    fun setParameter(body: ByteArray, contentType: String, extraHeaders: Map<String, String> = emptyMap()) {
        request(
            method = "SET_PARAMETER",
            uri = announceUrl,
            headers = mapOf("Content-Type" to contentType) + extraHeaders,
            body = body,
        )
    }

    /** Cheap no-op that keeps the receiver from timing the session out. */
    fun keepAlive() {
        request("OPTIONS", "*")
    }

    /**
     * Waits only briefly for the reply. A receiver that answers at all does so
     * in milliseconds; the one that does not is usually the reason for the
     * teardown -- a dead link -- and every reconnect would otherwise start with
     * a full read timeout of nothing.
     */
    fun teardown() {
        runCatching { socket.soTimeout = TEARDOWN_TIMEOUT_MILLIS }
        runCatching { request("TEARDOWN", announceUrl) }
    }

    // -- AirPlay 2 ------------------------------------------------------------

    /** `GET /info`: the receiver's own description, including the formats it streams. */
    fun info(): Map<String, Any?> = plist(request("GET", "/info").body)

    /**
     * One step of HomeKit pair-setup. HTTP/1.1 rather than RTSP, on the same
     * connection, and without a CSeq -- as pyatv sends it and a Denon AVC-X3800H
     * answers it.
     */
    fun pairingPost(path: String, body: ByteArray): ByteArray {
        val head = buildString {
            append("POST $path HTTP/1.1\r\n")
            append("User-Agent: AirPlay/320.20\r\n")
            append("Connection: keep-alive\r\n")
            append("X-Apple-HKP: 4\r\n")
            append("Content-Type: application/octet-stream\r\n")
            append("Content-Length: ${body.size}\r\n\r\n")
        }
        log("--> POST $path (${body.size} bytes)")
        output.write(head.toByteArray(Charsets.UTF_8))
        output.write(body)
        output.flush()
        val response = readResponse()
        log("<-- ${response.status} ${response.reason} (${response.body.size} bytes)")
        if (response.status !in 200..299) {
            throw RaopProtocolException("POST $path failed: ${response.status} ${response.reason}")
        }
        return response.body
    }

    /** Everything from here on is framed and encrypted; see [HapOutputStream]. */
    fun enableEncryption(writeKey: ByteArray, readKey: ByteArray) {
        output = HapOutputStream(socket.getOutputStream(), writeKey)
        input = BufferedInputStream(HapInputStream(socket.getInputStream(), readKey))
        log("RTSP channel encrypted")
    }

    /** An AirPlay 2 SETUP: a binary plist in, a binary plist out. */
    fun setupPlist(body: Map<String, Any?>): Map<String, Any?> = plist(
        request(
            method = "SETUP",
            uri = announceUrl,
            headers = mapOf("Content-Type" to PLIST_TYPE),
            body = BinaryPlist.encode(body),
        ).body,
    )

    /** AirPlay 2's RECORD carries no position; [flush] does. Same return as [record]. */
    fun recordAirPlay2(): Int? =
        request("RECORD", announceUrl).header("Audio-Latency")?.trim()?.toIntOrNull()

    /** Tells the receiver where the stream starts, as pyatv does straight after RECORD. */
    fun flush(sequence: Int, timestamp: Int) {
        request(
            method = "FLUSH",
            uri = announceUrl,
            headers = mapOf(
                "Range" to "npt=0-",
                "RTP-Info" to "seq=$sequence;rtptime=${timestamp.toUInt()}",
            ),
        )
    }

    /** AirPlay 2's keep-alive; a receiver that stops getting it may end the session. */
    fun feedback() {
        request("POST", "/feedback")
    }

    private fun plist(body: ByteArray): Map<String, Any?> {
        if (body.isEmpty()) return emptyMap()
        @Suppress("UNCHECKED_CAST")
        return BinaryPlist.decode(body) as? Map<String, Any?>
            ?: throw RaopProtocolException("reply was not a plist dictionary")
    }

    override fun close() {
        runCatching { socket.close() }
    }

    // -- request/response ----------------------------------------------------

    private fun request(
        method: String,
        uri: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
    ): RtspResponse {
        var response = send(method, uri, headers, body)

        // A 401 carries the challenge we need to build credentials; retry once.
        if (response.status == 401) {
            val challenge = response.header("WWW-Authenticate")
                ?: throw AuthenticationException("Receiver requires a password")
            val secret = password
                ?: throw AuthenticationException("This receiver requires a password")

            authorization = buildDigestAuthorization(challenge, method, uri, secret)
            response = send(method, uri, headers, body)
        }

        when (response.status) {
            in 200..299 -> return response
            401 -> throw AuthenticationException("Password rejected by receiver")
            // The canonical RAOP "someone else is streaming to me" reply.
            453 -> throw ReceiverBusyException()
            else -> throw RaopProtocolException(
                "$method failed: ${response.status} ${response.reason}",
            )
        }
    }

    private fun send(
        method: String,
        uri: String,
        headers: Map<String, String>,
        body: ByteArray?,
    ): RtspResponse {
        cSeq++

        val allHeaders = buildMap {
            put("CSeq", cSeq.toString())
            put("User-Agent", userAgent)
            put("Client-Instance", clientInstance)
            put("DACP-ID", clientInstance)
            put("Active-Remote", activeRemote)
            session?.let { put("Session", it) }
            authorization?.let { put("Authorization", it) }
            body?.let { put("Content-Length", it.size.toString()) }
            putAll(headers)
        }

        val head = buildString {
            append("$method $uri RTSP/1.0\r\n")
            allHeaders.forEach { (key, value) -> append("$key: $value\r\n") }
            append("\r\n")
        }

        // One line per request, headers included: enough to reconstruct a
        // failed handshake from a log after the fact.
        log("--> $method $uri " + allHeaders.entries.joinToString(" ") { "${it.key}=${it.value}" })
        return try {
            output.write(head.toByteArray(Charsets.UTF_8))
            body?.let { output.write(it) }
            output.flush()

            readReplyTo(cSeq).also { response ->
                log("<-- ${response.status} ${response.reason} ${response.headers}")
            }
        } catch (e: java.net.SocketTimeoutException) {
            // Distinguish "receiver said nothing" from "receiver said something
            // we mis-parsed"; they have completely different causes.
            log("<-- timeout after $method, ${input.available()} bytes buffered")
            throw e
        } catch (e: IOException) {
            // Anything but a timeout on an established connection — a reset, a
            // broken pipe — is the connection itself gone.
            closedByReceiver = true
            throw e
        }
    }

    /**
     * Reads until the reply carrying [expected] arrives, discarding stale ones.
     *
     * A receiver that answers after we have given up leaves its reply sitting
     * in the socket. Pairing replies with requests positionally then puts the
     * connection permanently one behind — every later read returns the previous
     * request's answer — and nothing ever resynchronises it.
     *
     * That is not hypothetical. A single transient timeout on an otherwise
     * healthy receiver was followed by six keep-alives in a row that each read
     * the *previous* keep-alive's reply, in 3 ms, and reported success. The
     * check that exists to notice a dead link had become one that could no
     * longer fail, and the round trip it publishes was measuring nothing.
     *
     * Discarding costs a stale reply we never wanted. Not discarding costs the
     * liveness signal for the rest of the session.
     */
    private fun readReplyTo(expected: Int): RtspResponse {
        val deadline = System.nanoTime() + REPLY_MATCH_BUDGET_NANOS
        while (true) {
            val response = readResponse()
            // Some receivers omit CSeq on error replies. Nothing to match on,
            // so take it: a wrong reply beats inventing a timeout.
            val cseq = response.header("CSeq")?.toIntOrNull() ?: return response
            if (cseq == expected) return response
            if (cseq > expected) {
                throw RaopProtocolException("Reply to CSeq $cseq, ahead of request $expected")
            }
            log("<-- discarded stale reply to CSeq $cseq while awaiting $expected")
            // Each read carries its own socket timeout, so without this a
            // receiver replaying a long backlog could hold the caller far
            // past the timeout it asked for.
            if (System.nanoTime() >= deadline) {
                throw java.net.SocketTimeoutException(
                    "No reply to CSeq $expected; receiver is replying to older requests",
                )
            }
        }
    }

    private fun readResponse(): RtspResponse {
        val statusLine = readLine() ?: run {
            closedByReceiver = true
            throw RaopProtocolException("Receiver closed the connection")
        }
        val parts = statusLine.split(' ', limit = 3)
        // AirPlay 2 pairing is HTTP/1.1 on the same connection.
        if (parts.size < 2 || !(parts[0].startsWith("RTSP") || parts[0].startsWith("HTTP"))) {
            throw RaopProtocolException("Malformed status line: $statusLine")
        }
        val status = parts[1].toIntOrNull()
            ?: throw RaopProtocolException("Malformed status code: $statusLine")

        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLine() ?: break
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            if (separator > 0) {
                headers[line.substring(0, separator).trim().lowercase()] =
                    line.substring(separator + 1).trim()
            }
        }

        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) throw RaopProtocolException("Truncated response body")
            read += n
        }

        return RtspResponse(status, parts.getOrElse(2) { "" }, headers, body)
    }

    /** Reads one CRLF-terminated line. Returns null at end of stream. */
    private fun readLine(): String? {
        val builder = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (builder.isEmpty()) null else builder.toString()
            if (b == '\n'.code) {
                if (builder.isNotEmpty() && builder.last() == '\r') {
                    builder.setLength(builder.length - 1)
                }
                return builder.toString()
            }
            builder.append(b.toChar())
        }
    }

    companion object {
        /**
         * Commercial receivers gate behaviour on this string. Sonos accepts
         * OPTIONS and ANNOUNCE from an unknown client but then silently drops
         * SETUP, which presents as a read timeout with nothing on the wire.
         * Every working RAOP sender presents itself as iTunes; so do we.
         */
        const val USER_AGENT = "iTunes/7.6.2 (Windows; N;)"

        /** What pyatv's AirPlay 2 sender presents, which a Denon accepted. */
        const val AIRPLAY2_USER_AGENT = "AirPlay/550.10"

        const val PLIST_TYPE = "application/x-apple-binary-plist"

        /**
         * How long [readReplyTo] may spend skipping stale replies before it
         * gives up. One read timeout's worth: a backlog drains at socket speed,
         * so anything slower than this is a receiver that is not going to
         * catch up.
         */
        private const val REPLY_MATCH_BUDGET_NANOS = 10_000_000_000L

        private const val TEARDOWN_TIMEOUT_MILLIS = 2_000
    }
}

/**
 * RFC 2617 MD5 digest, the scheme RAOP receivers use for password protection.
 * The username is always `iTunes`.
 */
internal fun buildDigestAuthorization(
    challenge: String,
    method: String,
    uri: String,
    password: String,
    username: String = "iTunes",
): String {
    fun field(name: String): String =
        Regex("""$name\s*=\s*"([^"]*)"""").find(challenge)?.groupValues?.get(1)
            ?: throw AuthenticationException("Malformed authentication challenge: missing $name")

    val realm = field("realm")
    val nonce = field("nonce")

    val ha1 = md5Hex("$username:$realm:$password")
    val ha2 = md5Hex("$method:$uri")
    val response = md5Hex("$ha1:$nonce:$ha2")

    return """Digest username="$username", realm="$realm", nonce="$nonce", """ +
        """uri="$uri", response="$response""""
}

/**
 * Extracts the value from a `volume: -15.000000` parameter body.
 *
 * Kept separate and pure so the parsing is testable without a receiver.
 * Receivers vary in spacing, case and decimal formatting, and some return
 * several parameters in one body.
 */
internal fun parseVolumeParameter(body: String): Float? =
    body.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith("volume:", ignoreCase = true) }
        ?.substringAfter(':')
        ?.trim()
        ?.toFloatOrNull()

internal fun md5Hex(value: String): String =
    MessageDigest.getInstance("MD5")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

private fun randomHex(length: Int): String =
    (1..length).map { "0123456789ABCDEF".random() }.joinToString("")

// java.util rather than android.util, so the handshake also runs in JVM tests.
private fun base64(bytes: ByteArray): String = java.util.Base64.getEncoder().encodeToString(bytes)
