package com.airtone.protocol

import java.net.ServerSocket
import java.net.SocketTimeoutException
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replies are paired with requests by CSeq, not arrival order. On a loopback
 * socket, since what's under test is what a timeout leaves in it.
 *
 * [a late reply does not answer the next request] is from a real log: one
 * timeout left every later keep-alive reading the previous reply and reporting
 * success.
 */
class RtspReplyMatchingTest {

    /** Serves canned replies, one per request line it reads. */
    private class FakeReceiver(private val replies: List<String?>) : AutoCloseable {
        private val server = ServerSocket(0)
        val port: Int get() = server.localPort
        private val worker = thread(isDaemon = true) {
            runCatching {
                server.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader()
                    val output = socket.getOutputStream()
                    for (reply in replies) {
                        // Drain one request: headers up to the blank line.
                        while (true) {
                            val line = input.readLine() ?: return@use
                            if (line.isEmpty()) break
                        }
                        if (reply == null) continue // Deliberate silence.
                        output.write(reply.toByteArray())
                        output.flush()
                    }
                    // Hold the connection open so the client sees timeouts
                    // rather than end-of-stream.
                    Thread.sleep(30_000)
                }
            }
        }

        override fun close() {
            runCatching { server.close() }
            worker.interrupt()
        }
    }

    private fun ok(cseq: Int) =
        "RTSP/1.0 200 OK\r\nCSeq: $cseq\r\nServer: AirTunes/366.0\r\n\r\n"

    private fun client(port: Int) =
        RtspClient("127.0.0.1", port, password = null, log = {})
            .apply { connect(connectTimeoutMillis = 2_000, readTimeoutMillis = 300) }

    @Test
    fun `a late reply does not answer the next request`() {
        // The receiver says nothing to the first keep-alive, then answers it
        // just as the second goes out.
        FakeReceiver(listOf(null, ok(1))).use { receiver ->
            client(receiver.port).use { client ->
                assertTrue(runCatching { client.keepAlive() }.exceptionOrNull() is SocketTimeoutException)

                // The stale reply to CSeq 1 is now waiting in the socket. It
                // must be discarded, not handed back as the answer to CSeq 2.
                assertTrue(
                    "second keep-alive accepted the first one's reply",
                    runCatching { client.keepAlive() }.exceptionOrNull() is SocketTimeoutException,
                )
            }
        }
    }

    @Test
    fun `a backlog is skipped to reach the current reply`() {
        // Three requests go unanswered, then the receiver catches up and sends
        // every reply at once. Only the last one is ours.
        FakeReceiver(listOf(null, null, null, ok(1) + ok(2) + ok(3) + ok(4))).use { receiver ->
            client(receiver.port).use { client ->
                repeat(3) { runCatching { client.keepAlive() } }
                client.keepAlive() // Must find CSeq 4 behind the three stale ones.
            }
        }
    }

    @Test
    fun `a reply carrying no CSeq is still accepted`() {
        // Some receivers omit it on errors. Refusing those would turn a reply
        // we could act on into a timeout we cannot.
        FakeReceiver(listOf("RTSP/1.0 200 OK\r\nServer: AirTunes/366.0\r\n\r\n")).use { receiver ->
            client(receiver.port).use { client -> client.keepAlive() }
        }
    }

    @Test
    fun `a reply from the future is a protocol error`() {
        FakeReceiver(listOf(ok(9))).use { receiver ->
            client(receiver.port).use { client ->
                val failure = runCatching { client.keepAlive() }.exceptionOrNull()
                assertTrue("$failure", failure is RaopProtocolException)
                assertEquals(
                    "Reply to CSeq 9, ahead of request 1",
                    failure?.message,
                )
            }
        }
    }

    @Test
    fun `a timeout leaves the connection usable but a hang-up does not`() {
        FakeReceiver(listOf(null)).use { receiver ->
            client(receiver.port).use { client ->
                runCatching { client.keepAlive() }
                assertFalse(client.closedByReceiver)
            }
        }

        ServerSocket(0).use { server ->
            // Reads one request and hangs up without answering, as a receiver
            // ending the session does.
            thread(isDaemon = true) {
                runCatching {
                    server.accept().use { socket ->
                        val input = socket.getInputStream().bufferedReader()
                        while (input.readLine()?.isNotEmpty() == true) {}
                    }
                }
            }
            client(server.localPort).use { client ->
                assertTrue(runCatching { client.keepAlive() }.isFailure)
                assertTrue(client.closedByReceiver)
            }
        }
    }

    @Test
    fun `IPv6 addresses format cleanly for RTSP URIs and SDP lines`() {
        assertEquals("[fe80::1]", formatUriHost("fe80::1%wlan0"))
        assertEquals("[2001:db8::2]", formatUriHost("[2001:db8::2]"))
        assertEquals("192.168.1.5", formatUriHost("192.168.1.5"))

        assertEquals("IN IP6 fe80::1", formatSdpAddress("fe80::1%wlan0"))
        assertEquals("IN IP4 192.168.1.5", formatSdpAddress("192.168.1.5"))
    }

    @Test
    fun `digest authorization recomputes HA2 per method and URI`() {
        val seenAuthorizations = mutableListOf<Triple<String, String, String>>()
        ServerSocket(0).use { server ->
            val worker = thread(isDaemon = true) {
                runCatching {
                    server.accept().use { socket ->
                        val input = socket.getInputStream().bufferedReader()
                        val output = socket.getOutputStream()
                        var challenged = false
                        while (true) {
                            val requestLine = input.readLine() ?: break
                            val headers = mutableMapOf<String, String>()
                            var contentLength = 0
                            while (true) {
                                val line = input.readLine() ?: return@use
                                if (line.isEmpty()) break
                                val key = line.substringBefore(':').trim().lowercase()
                                val value = line.substringAfter(':').trim()
                                headers[key] = value
                                if (key == "content-length") contentLength = value.toInt()
                            }
                            if (contentLength > 0) {
                                val chars = CharArray(contentLength)
                                var read = 0
                                while (read < contentLength) {
                                    val n = input.read(chars, read, contentLength - read)
                                    if (n < 0) break
                                    read += n
                                }
                            }
                            val parts = requestLine.split(' ')
                            val method = parts[0]
                            val uri = parts[1]
                            val cseq = headers["cseq"] ?: "1"
                            val auth = headers["authorization"]
                            if (!challenged) {
                                challenged = true
                                output.write(
                                    (
                                        "RTSP/1.0 401 Unauthorized\r\nCSeq: $cseq\r\n" +
                                            "WWW-Authenticate: Digest realm=\"raop\", nonce=\"n1\"\r\n\r\n"
                                        ).toByteArray(),
                                )
                            } else {
                                seenAuthorizations += Triple(method, uri, auth.orEmpty())
                                val expectedHa1 = md5Hex("iTunes:raop:secret")
                                val expectedHa2 = md5Hex("$method:$uri")
                                val expectedResponse = md5Hex("$expectedHa1:n1:$expectedHa2")
                                val status = if (auth?.contains("""response="$expectedResponse"""") == true) {
                                    "200 OK"
                                } else {
                                    "401 Unauthorized"
                                }
                                output.write("RTSP/1.0 $status\r\nCSeq: $cseq\r\n\r\n".toByteArray())
                            }
                            output.flush()
                        }
                    }
                }
            }

            RtspClient("127.0.0.1", server.localPort, password = "secret", log = {}).use { client ->
                client.connect(connectTimeoutMillis = 2_000, readTimeoutMillis = 1_000)
                client.options()
                client.announce("v=0\r\n")
            }
            worker.join(2_000)
        }

        assertEquals(2, seenAuthorizations.size)
        assertEquals("OPTIONS", seenAuthorizations[0].first)
        assertEquals("*", seenAuthorizations[0].second)
        assertEquals("ANNOUNCE", seenAuthorizations[1].first)
        assertTrue(seenAuthorizations[1].second.startsWith("rtsp://"))
        assertTrue(seenAuthorizations[0].third != seenAuthorizations[1].third)
    }
}
