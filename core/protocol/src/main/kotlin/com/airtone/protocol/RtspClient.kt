package com.airtone.protocol

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import kotlin.random.Random

/** A receiver refused the session because another sender already holds it. */
class ReceiverBusyException : Exception("Receiver is already streaming from another device")

/** The receiver requires a password ([rejected] = false), or the one supplied was rejected ([rejected] = true). */
class AuthenticationException(message: String, val rejected: Boolean = true) : Exception(message)

/** Any other protocol-level failure. */
class RaopProtocolException(message: String) : Exception(message)

/**
 * The TCP connection could not be made at all. Says nothing about the codec,
 * so negotiation must not spend a candidate on it.
 */
class ReceiverUnreachableException(receiverName: String, cause: Throwable) :
    Exception("Could not connect to $receiverName", cause)

/** The receiver stopped answering keep-alives; see `RaopSession.watchLink`. */
class ControlChannelSilentException(receiverName: String) :
    Exception("$receiverName stopped answering")

data class ServerPorts(val audio: Int, val control: Int, val timing: Int)

data class RtspResponse(
    val status: Int,
    val reason: String,
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    fun header(name: String): String? = headers[name.lowercase()]
}

/** Blocking RTSP control connection to a RAOP receiver, spoken over a raw socket. */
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

    /** The receiver closed or reset the connection; unlike a timeout, it is final. */
    @Volatile var closedByReceiver = false
        private set

    private var cSeq = 0
    private var session: String? = null
    // Recomputed per request from this challenge: RFC 2617 HA2 binds the method and URI.
    private var digestChallenge: String? = null

    /** Our address on the interface that reaches the receiver; used in SDP. */
    lateinit var localAddress: String
        private set

    private val clientInstance = randomHex(16)
    private val activeRemote = Random.nextInt(Int.MAX_VALUE).toString()
    private val sessionId = Random.nextInt(Int.MAX_VALUE).toString()

    /**
     * Named by the *receiver's* IP: some receivers accept ANNOUNCE either way
     * but silently ignore SETUP when the URL names the sender.
     */
    private val announceUrl: String
        get() = "rtsp://${formatUriHost(if (addressSessionBySender) localAddress else host)}/$sessionId"

    fun connect(connectTimeoutMillis: Int = 5_000, readTimeoutMillis: Int = 10_000) {
        // Not `Socket().apply { ... }`: in there `port` is Socket.getPort(), 0.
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

    /** Opening handshake. The Apple-Challenge reply authenticates the receiver; unchecked. */
    fun options() {
        val challenge = ByteArray(16).also { SecureRandom().nextBytes(it) }
        request(
            method = "OPTIONS",
            uri = "*",
            headers = mapOf("Apple-Challenge" to base64(challenge)),
        )
    }

    /**
     * Required before ANNOUNCE by receivers advertising MFi-SAP (`et=4`), which
     * otherwise answer 403.
     *
     * The body is a version byte and an X25519 public key. The shared secret is
     * never used (the stream is `et=0`), and any 32 bytes are a valid key, so a
     * random one saves depending on the platform's "XDH".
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

        val fields = transport.split(';').map { it.trim() }
        fun portOf(key: String): Int? = fields
            .firstOrNull { it.startsWith("$key=") }
            ?.substringAfter('=')
            ?.trim()
            ?.toIntOrNull()

        // Omitted control/timing ports mean the audio port is reused.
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
     * or **null when it states none** (usual); no default here, so ours is never
     * shown as the receiver's word.
     */
    fun record(initialSequence: Int, initialTimestamp: Int): Int? {
        val response = request(
            method = "RECORD",
            uri = announceUrl,
            headers = mapOf(
                "Range" to "npt=0-",
                // Unsigned on the wire; a negative Int would print "rtptime=-123…".
                "RTP-Info" to "seq=$initialSequence;rtptime=${initialTimestamp.toUInt()}",
            ),
        )
        return response.header("Audio-Latency")?.trim()?.toIntOrNull()
    }

    /** Volume in AirPlay's dB scale: -144 is mute, -30..0 is the usable range. */
    fun setVolume(decibels: Float) {
        // Six decimals, as iTunes sends. Locale.ROOT, or some languages send a
        // decimal comma.
        setParameter("volume: %.6f\r\n".format(Locale.ROOT, decibels).toByteArray(), "text/parameters")
    }

    /**
     * Playback position as start/current/end RTP timestamps. Without it a
     * receiver can accept the stream and stay silent.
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
     * Waits only briefly: a live receiver answers in milliseconds, and a dead
     * link is usually why we're tearing down.
     */
    fun teardown() {
        runCatching { socket.soTimeout = TEARDOWN_TIMEOUT_MILLIS }
        runCatching { request("TEARDOWN", announceUrl) }
    }

    // -- AirPlay 2 ------------------------------------------------------------

    /** `GET /info`: the receiver's own description, including the formats it streams. */
    fun info(): Map<String, Any?> = plist(request("GET", "/info").body)

    /** One step of HomeKit pair-setup: HTTP/1.1 on the same connection, no CSeq. */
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
        when (response.status) {
            in 200..299 -> return response.body
            401 -> throw AuthenticationException("Pairing authentication failed", rejected = password != null)
            453 -> throw ReceiverBusyException()
            else -> throw RaopProtocolException("POST $path failed: ${response.status} ${response.reason}")
        }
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
                ?: throw AuthenticationException("Receiver requires a password", rejected = false)
            if (password == null) {
                throw AuthenticationException("This receiver requires a password", rejected = false)
            }

            digestChallenge = challenge
            response = send(method, uri, headers, body)
        }

        when (response.status) {
            in 200..299 -> return response
            401 -> throw AuthenticationException("Password rejected by receiver", rejected = true)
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
            digestChallenge?.let { challenge ->
                password?.let { secret ->
                    put("Authorization", buildDigestAuthorization(challenge, method, uri, secret))
                }
            }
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
            // Silence and a mis-parse have different causes.
            log("<-- timeout after $method, ${input.available()} bytes buffered")
            throw e
        } catch (e: IOException) {
            // Anything but a timeout means the connection itself is gone.
            closedByReceiver = true
            throw e
        }
    }

    /**
     * Reads until the reply carrying [expected] arrives, discarding stale ones.
     *
     * A late reply left in the socket would put positional matching one behind
     * for good, and the keep-alive could no longer notice a dead link. See
     * `RtspReplyMatchingTest`.
     */
    private fun readReplyTo(expected: Int): RtspResponse {
        val deadline = System.nanoTime() + REPLY_MATCH_BUDGET_NANOS
        while (true) {
            val response = readResponse()
            // Some receivers omit CSeq on error replies: take it.
            val cseq = response.header("CSeq")?.toIntOrNull() ?: return response
            if (cseq == expected) return response
            if (cseq > expected) {
                throw RaopProtocolException("Reply to CSeq $cseq, ahead of request $expected")
            }
            log("<-- discarded stale reply to CSeq $cseq while awaiting $expected")
            // Each read has its own timeout, so a long backlog could overrun the caller's.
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
            throw EOFException("Receiver closed the connection")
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
            val line = readLine() ?: run {
                closedByReceiver = true
                throw EOFException("Truncated RTSP headers")
            }
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            if (separator > 0) {
                headers[line.substring(0, separator).trim().lowercase()] =
                    line.substring(separator + 1).trim()
            }
        }

        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length < 0 || length > MAX_BODY_BYTES) {
            throw RaopProtocolException("Invalid Content-Length: $length")
        }
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) {
                closedByReceiver = true
                throw EOFException("Truncated response body")
            }
            read += n
        }

        return RtspResponse(status, parts.getOrElse(2) { "" }, headers, body)
    }

    /** Null at end of stream. */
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
         * Receivers gate behaviour on this: some silently drop SETUP from an
         * unknown client. Working RAOP senders all present as iTunes.
         */
        const val USER_AGENT = "iTunes/7.6.2 (Windows; N;)"

        /** What pyatv's AirPlay 2 sender presents. */
        const val AIRPLAY2_USER_AGENT = "AirPlay/550.10"

        const val PLIST_TYPE = "application/x-apple-binary-plist"

        /** How long [readReplyTo] may skip stale replies: a backlog drains at socket speed. */
        private const val REPLY_MATCH_BUDGET_NANOS = 10_000_000_000L

        private const val TEARDOWN_TIMEOUT_MILLIS = 2_000
        private const val MAX_BODY_BYTES = 4 * 1024 * 1024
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
        Regex("""\b$name\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE).find(challenge)?.groupValues?.get(1)
            ?: throw AuthenticationException("Malformed authentication challenge: missing $name")

    val realm = field("realm")
    val nonce = field("nonce")

    val ha1 = md5Hex("$username:$realm:$password")
    val ha2 = md5Hex("$method:$uri")
    val response = md5Hex("$ha1:$nonce:$ha2")

    return """Digest username="$username", realm="$realm", nonce="$nonce", """ +
        """uri="$uri", response="$response""""
}

internal fun md5Hex(value: String): String =
    MessageDigest.getInstance("MD5")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

private fun randomHex(length: Int): String =
    (1..length).map { "0123456789ABCDEF".random() }.joinToString("")

// java.util rather than android.util, so the handshake also runs in JVM tests.
private fun base64(bytes: ByteArray): String = java.util.Base64.getEncoder().encodeToString(bytes)

private fun bareAddress(address: String): String =
    address.removePrefix("[").removeSuffix("]").substringBefore('%')

/** Brackets IPv6 literals and drops interface scope IDs for valid RTSP URIs. */
internal fun formatUriHost(address: String): String {
    val bare = bareAddress(address)
    return if (':' in bare) "[$bare]" else bare
}

/** Formats an IPv4 or IPv6 address field for SDP `o=` and `c=` lines. */
internal fun formatSdpAddress(address: String): String {
    val bare = bareAddress(address)
    return if (':' in bare) "IN IP6 $bare" else "IN IP4 $bare"
}
