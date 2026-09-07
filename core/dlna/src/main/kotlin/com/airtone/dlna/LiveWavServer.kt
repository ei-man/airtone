package com.airtone.dlna

import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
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

    val remoteAddress: String get() = socket.inetAddress.hostAddress.orEmpty()

    override fun close() {
        runCatching { socket.close() }
    }
}

/**
 * The HTTP side of DLNA: renderers pull, so the phone has to serve.
 *
 * One server for the whole session, one URL per receiver. A request is
 * answered on its own thread, because a renderer holds its connection open for
 * as long as it plays; there is nothing to multiplex.
 *
 * Every GET is answered `200` with no length and `Connection: close`, whatever
 * the request says. A Sonos was measured opening the stream three times before
 * settling -- plain, then with a `Range` past the declared size, then plain
 * again -- and playing when all three were answered this way; a Denon fetches
 * once. Nothing in the reply depends on the request, so nothing is parsed
 * beyond the path.
 */
class LiveWavServer(private val log: (String) -> Unit = {}) : Closeable {

    fun interface StreamHandler {
        /** Called on the connection's thread once the response headers are sent. */
        fun serve(connection: StreamConnection)
    }

    private val socket = ServerSocket(0)
    private val handlers = ConcurrentHashMap<String, StreamHandler>()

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
        val authority = if (':' in host) "[$host]" else host
        return "http://$authority:$port/stream/$token.wav"
    }

    private fun handle(client: Socket) {
        var connection: StreamConnection? = null
        try {
            client.soTimeout = HEADER_TIMEOUT_MILLIS
            client.tcpNoDelay = true
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.ISO_8859_1))
            val request = reader.readLine() ?: return
            val headers = HashMap<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
            client.soTimeout = 0

            val parts = request.split(' ')
            val method = parts.getOrNull(0).orEmpty()
            val path = parts.getOrNull(1).orEmpty()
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
            connection?.close() ?: runCatching { client.close() }
        }
    }

    override fun close() {
        running = false
        handlers.clear()
        runCatching { socket.close() }
        acceptor.join(1_000)
    }

    private companion object {
        const val HEADER_TIMEOUT_MILLIS = 5_000
        val TOKEN_PATH = Regex("""/stream/([A-Za-z0-9]+)\.wav""")
    }
}
