package com.airtone.dlna

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * One renderer's fetch of its stream. [serve] owns the socket for the life of
 * the connection; [headers] are the request's, lower-cased.
 */
class StreamConnection internal constructor(
    private val socket: Socket,
    val headers: Map<String, String>,
) : Closeable {
    val output: OutputStream get() = socket.getOutputStream()

    override fun close() {
        runCatching { socket.close() }
    }
}

/**
 * The HTTP side of DLNA: one server per session, one URL per receiver, a thread
 * per request as a renderer holds it open while it plays.
 *
 * Every GET gets `200`, no length, `Connection: close`, whatever it asks: some
 * renderers open the stream several times, one with a `Range` past the end, and
 * only play when answered this way.
 */
class LiveWavServer(private val log: (String) -> Unit = {}) : Closeable {

    fun interface StreamHandler {
        /** Called on the connection's thread once the response headers are sent. */
        fun serve(connection: StreamConnection)
    }

    private val socket = ServerSocket(0)
    private val handlers = ConcurrentHashMap<String, StreamHandler>()
    private val clients = ConcurrentHashMap.newKeySet<Socket>()

    @Volatile private var running = true

    val port: Int get() = socket.localPort

    private val acceptor = thread(name = "dlna-http", isDaemon = true) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (e: IOException) {
                if (running) log("accept failed: ${e.message}")
                break
            }
            thread(name = "dlna-http-${client.port}", isDaemon = true) { handle(client) }
        }
    }

    fun register(token: String, handler: StreamHandler) {
        handlers[token] = handler
    }

    fun unregister(token: String) {
        handlers.remove(token)
    }

    fun urlFor(host: String, token: String): String {
        val bare = host.removePrefix("[").removeSuffix("]").substringBefore('%')
        val authority = if (':' in bare) "[$bare]" else bare
        return "http://$authority:$port/stream/$token.wav"
    }

    private fun handle(client: Socket) {
        clients += client
        var connection: StreamConnection? = null
        try {
            client.soTimeout = HEADER_TIMEOUT_MILLIS
            client.tcpNoDelay = true
            val input = client.getInputStream()
            val request = readHeaderLine(input) ?: return
            val headers = HashMap<String, String>()
            var headerLines = 0
            while (headerLines < MAX_HEADER_LINES) {
                val line = readHeaderLine(input) ?: break
                if (line.isEmpty()) break
                headerLines++
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
            client.soTimeout = 0

            val parts = request.split(' ')
            val method = parts.getOrNull(0).orEmpty()
            val target = parts.getOrNull(1).orEmpty()
            val path = target.substringBefore('?').let { raw ->
                if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
                    runCatching { URL(raw).path }.getOrDefault(raw)
                } else {
                    raw
                }
            }
            val token = TOKEN_PATH.matchEntire(path)?.groupValues?.get(1)
            val handler = token?.let(handlers::get)
            val out = client.getOutputStream()

            if (handler == null || (method != "GET" && method != "HEAD")) {
                log("$method $path from ${client.inetAddress.hostAddress}: not found")
                out.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray())
                out.flush()
                return
            }

            out.write(
                ("HTTP/1.1 200 OK\r\n" +
                    "Content-Type: audio/wav\r\n" +
                    "Connection: close\r\n" +
                    "transferMode.dlna.org: Streaming\r\n" +
                    "contentFeatures.dlna.org: ${Didl.CONTENT_FEATURES}\r\n" +
                    "\r\n").toByteArray(Charsets.US_ASCII),
            )
            out.flush()
            if (method == "HEAD") return

            connection = StreamConnection(client, headers)
            handler.serve(connection)
        } catch (e: SocketException) {
            // The renderer went away; the handler has already been told, if it was serving.
        } catch (e: IOException) {
            if (running) log("connection from ${client.inetAddress.hostAddress} failed: ${e.message}")
        } finally {
            clients.remove(client)
            connection?.close() ?: runCatching { client.close() }
        }
    }

    private fun readHeaderLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < MAX_HEADER_LINE_BYTES) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
        }
        throw IOException("HTTP header line too long")
    }

    override fun close() {
        running = false
        handlers.clear()
        runCatching { socket.close() }
        clients.toList().forEach { runCatching { it.close() } }
        acceptor.join(1_000)
    }

    private companion object {
        const val HEADER_TIMEOUT_MILLIS = 5_000
        const val MAX_HEADER_LINE_BYTES = 8 * 1024
        const val MAX_HEADER_LINES = 64
        val TOKEN_PATH = Regex("""/stream/([A-Za-z0-9]+)\.wav""")
    }
}
