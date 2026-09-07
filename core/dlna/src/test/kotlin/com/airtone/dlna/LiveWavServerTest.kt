package com.airtone.dlna

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LiveWavServerTest {

    @Test
    fun `serves a registered stream with the DLNA headers and hands the body to the handler`() {
        LiveWavServer().use { server ->
            val served = CountDownLatch(1)
            server.register("abc") { connection ->
                connection.output.write("body".toByteArray())
                connection.output.flush()
                served.countDown()
            }

            Socket("127.0.0.1", server.port).use { socket ->
                socket.getOutputStream().write(
                    "GET /stream/abc.wav HTTP/1.1\r\nHost: x\r\nRANGE: bytes=4294967339-\r\n\r\n".toByteArray(),
                )
                socket.getOutputStream().flush()
                val response = ByteArrayOutputStream()
                socket.getInputStream().copyTo(response)
                val text = response.toString(Charsets.ISO_8859_1.name())
                assertTrue(text, text.startsWith("HTTP/1.1 200 OK\r\n"))
                assertTrue(text, text.contains("Content-Type: audio/wav\r\n"))
                assertTrue(text, text.contains("Connection: close\r\n"))
                assertTrue(text, text.contains("transferMode.dlna.org: Streaming\r\n"))
                assertTrue(text, text.contains("contentFeatures.dlna.org: ${Didl.CONTENT_FEATURES}\r\n"))
                assertTrue(text, text.endsWith("\r\n\r\nbody"))
            }
            assertTrue(served.await(2, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `unknown streams are not found`() {
        LiveWavServer().use { server ->
            val connection = URL(server.urlFor("127.0.0.1", "nope")).openConnection() as HttpURLConnection
            assertEquals(404, connection.responseCode)
            connection.disconnect()
        }
    }

    @Test
    fun `urls`() {
        LiveWavServer().use { server ->
            assertEquals("http://10.0.0.2:${server.port}/stream/t.wav", server.urlFor("10.0.0.2", "t"))
            assertEquals("http://[fe80::1]:${server.port}/stream/t.wav", server.urlFor("fe80::1", "t"))
        }
    }
}
