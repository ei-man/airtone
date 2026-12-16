package com.airtone.dlna

import com.airtone.log.ProtocolLog
import com.airtone.model.AudioSink
import com.airtone.model.Capabilities
import com.airtone.model.DlnaEndpoint
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import com.airtone.model.ReceiverHungUpException
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class DlnaSessionTest {

    @get:Rule
    val temp = TemporaryFolder()

    /** Enough of a renderer to be told what to play and to go and fetch it. */
    private class FakeRenderer(private val slowInitialDrainMillis: Long = 0L) {
        val http: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val actions = CopyOnWriteArrayList<String>()
        val fetched = ByteArrayOutputStream()
        var beforeTransportInfo: () -> Unit = {}
        val fetchDone = CountDownLatch(1)
        @Volatile var uri: String? = null
        @Volatile var wanted = 0
        @Volatile var transportState: String = ""
        @Volatile var transportStatus: String = ""
        @Volatile var reportedUri: String? = null

        init {
            // Otherwise the JDK client can reuse a socket the renderer is already closing.
            http.createContext("/AVTransport") { exchange ->
                val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
                val action = exchange.requestHeaders.getFirst("SOAPACTION").substringAfter('#').trim('"')
                actions += action
                if (action == "SetAVTransportURI") {
                    uri = Xml.unescape(Regex("<CurrentURI>(.*?)</CurrentURI>").find(body)!!.groupValues[1])
                }
                if (action == "Play") thread { fetch() }
                val payload = when (action) {
                    "GetTransportInfo" -> buildString {
                        beforeTransportInfo()
                        if (transportState.isNotEmpty()) {
                            append("<CurrentTransportState>${Xml.escape(transportState)}</CurrentTransportState>")
                        }
                        if (transportStatus.isNotEmpty()) {
                            append("<CurrentTransportStatus>${Xml.escape(transportStatus)}</CurrentTransportStatus>")
                        }
                    }
                    "GetMediaInfo" -> (reportedUri ?: uri)?.let { "<CurrentURI>${Xml.escape(it)}</CurrentURI>" }.orEmpty()
                    else -> ""
                }
                val response = "<s:Envelope><s:Body><u:${action}Response>$payload</u:${action}Response></s:Body></s:Envelope>".toByteArray()
                exchange.responseHeaders.set("Connection", "close")
                exchange.sendResponseHeaders(200, response.size.toLong())
                exchange.responseBody.use { it.write(response) }
            }
            http.createContext("/RenderingControl") { exchange ->
                val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
                actions += "SetVolume=" + Regex("<DesiredVolume>(\\d+)</DesiredVolume>").find(body)!!.groupValues[1]
                exchange.responseHeaders.set("Connection", "close")
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.close()
            }
            http.start()
        }

        private fun fetch() {
            val target = URL(uri!!)
            val input = if (slowInitialDrainMillis > 0L) {
                val socket = Socket()
                // Force small TCP window so large silence backpressures the writer.
                socket.receiveBufferSize = 4096
                socket.connect(InetSocketAddress(target.host, target.port))
                val out = socket.getOutputStream()
                out.write("GET ${target.file} HTTP/1.1\r\nHost: ${target.host}:${target.port}\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                val stream = socket.getInputStream()
                // Advance past HTTP response headers (\r\n\r\n).
                var matched = 0
                while (matched < 4) {
                    val b = stream.read()
                    if (b < 0) break
                    val expected = if (matched % 2 == 0) '\r'.code else '\n'.code
                    matched = if (b == expected) matched + 1 else if (b == '\r'.code) 1 else 0
                }
                stream
            } else {
                target.openConnection().getInputStream()
            }
            input.use { stream ->
                val buffer = ByteArray(8192)
                var slept = false
                while (fetched.size() < wanted) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    synchronized(fetched) { fetched.write(buffer, 0, read) }
                    if (!slept && slowInitialDrainMillis > 0L) {
                        slept = true
                        Thread.sleep(slowInitialDrainMillis)
                    }
                }
            }
            fetchDone.countDown()
        }

        fun endpoint() = DlnaEndpoint(
            udn = "uuid:fake",
            descriptionUrl = "http://127.0.0.1:${http.address.port}/desc.xml",
            avTransportUrl = "http://127.0.0.1:${http.address.port}/AVTransport",
            renderingControlUrl = "http://127.0.0.1:${http.address.port}/RenderingControl",
            model = "Fake",
            manufacturer = null,
        )

        fun stop() = http.stop(0)
    }

    private lateinit var renderer: FakeRenderer
    private lateinit var server: LiveWavServer
    private lateinit var log: ProtocolLog

    @Before
    fun setUp() {
        renderer = FakeRenderer()
        server = LiveWavServer()
        log = ProtocolLog(temp.newFolder())
    }

    @After
    fun tearDown() {
        server.close()
        renderer.stop()
        log.close()
    }

    private fun receiver() = Receiver(
        id = "uuid:fake",
        name = "Fake",
        host = "127.0.0.1",
        port = 0,
        capabilities = Capabilities(),
        dlna = renderer.endpoint(),
        preferredProtocol = Protocol.DLNA,
    )

    @Test
    fun `tells the renderer to play, leads with the depth in silence, then streams the audio`() {
        val session = DlnaSession(receiver(), server, 44100, log, initialOffsetMillis = -100)
        val packet = ShortArray(AudioSink.FRAMES_PER_PACKET * 2) { 0x0101 }
        val audioBytes = packet.size * 2 * 3
        renderer.wanted = Int.MAX_VALUE

        session.open(groupTimestamp = 0, groupLatencyFrames = 22050 - 22050 % 352, initialVolumeLevel = 37)
        assertEquals(listOf("SetAVTransportURI", "SetVolume=37", "Play"), renderer.actions)
        assertEquals(22050 - 22050 % 352, session.targetLatencyFrames)
        assertEquals(session.targetLatencyFrames - 4410, session.primeFrames)
        assertEquals(1, session.fetches)

        session.primeTo(1_000)
        assertEquals(1_000, session.nextTimestamp)
        repeat(3) { session.sendFrames(packet, AudioSink.FRAMES_PER_PACKET, 1_000 + it * 352) }
        assertEquals(1_000 + 3 * 352, session.nextTimestamp)

        // Nothing but zeros between the header and the audio, and at least the primed amount of them.
        var bytes = ByteArray(0)
        var firstAudio = 44
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            bytes = synchronized(renderer.fetched) { renderer.fetched.toByteArray() }
            firstAudio = 44
            while (firstAudio < bytes.size && bytes[firstAudio] == 0.toByte()) firstAudio++
            if (bytes.size - firstAudio >= audioBytes) break
            Thread.sleep(20)
        }
        assertEquals(3L, session.packetsSent)
        assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
        assertTrue("silence ${firstAudio - 44} bytes", firstAudio - 44 >= session.primeFrames * 4)
        assertEquals(0, (firstAudio - 44) % 4)
        assertTrue(bytes.size - firstAudio >= audioBytes)
        assertTrue(bytes.copyOfRange(firstAudio, firstAudio + audioBytes).all { it == 1.toByte() })

        session.close()
        assertEquals("Stop", renderer.actions.last())
        assertTrue(renderer.fetchDone.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun `moving the offset mid-stream inserts silence or skips audio`() {
        val session = DlnaSession(receiver(), server, 44100, log)
        renderer.wanted = Int.MAX_VALUE
        session.open(groupTimestamp = 0, groupLatencyFrames = 22050 - 22050 % 352, initialVolumeLevel = 10)
        fun packet(value: Short) = ShortArray(AudioSink.FRAMES_PER_PACKET * 2) { value }
        fun fetched() = synchronized(renderer.fetched) { renderer.fetched.toByteArray() }
        fun awaitEnding(value: Byte, bytes: Int): ByteArray {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (System.nanoTime() < deadline) {
                val now = fetched()
                if (now.size >= bytes && now.takeLast(bytes).all { it == value }) return now
                Thread.sleep(10)
            }
            throw AssertionError("stream never ended in $bytes bytes of $value")
        }
        val packetBytes = AudioSink.FRAMES_PER_PACKET * 4

        session.sendFrames(packet(0x0101), AudioSink.FRAMES_PER_PACKET, 0)
        val before = awaitEnding(1, packetBytes).size

        // 10 ms later: 441 frames of silence ahead of the next packet.
        session.offsetMillis = 10
        session.sendFrames(packet(0x0202), AudioSink.FRAMES_PER_PACKET, 352)
        val later = awaitEnding(2, packetBytes)
        assertEquals(before + 441 * 4 + packetBytes, later.size)
        assertTrue(later.copyOfRange(before, before + 441 * 4).all { it == 0.toByte() })

        // Back to 0: the next 441 frames are dropped, all of one packet and 89 of the next.
        session.offsetMillis = 0
        session.sendFrames(packet(0x0303), AudioSink.FRAMES_PER_PACKET, 704)
        session.sendFrames(packet(0x0404), AudioSink.FRAMES_PER_PACKET, 1056)
        val earlier = awaitEnding(4, (352 - 89) * 4)
        assertEquals(later.size + (352 - 89) * 4, earlier.size)

        session.close()
        assertTrue(renderer.fetchDone.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun `a joiner adopts the group's depth and clock`() {
        val session = DlnaSession(receiver(), server, 48000, log)
        renderer.wanted = Int.MAX_VALUE
        session.open(groupTimestamp = 5_000, groupLatencyFrames = 88_000, initialVolumeLevel = 10)
        assertEquals(88_000, session.targetLatencyFrames)
        assertEquals(88_000, session.primeFrames)
        assertEquals(5_000, session.nextTimestamp)
        assertEquals(48000, session.sampleRate)
        session.close()
        assertTrue(renderer.fetchDone.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun `a renderer that stops fetching but still answers has hung up`() {
        val failures = streamUntilTheRendererLetsGo(answersAfterwards = true)
        assertTrue(failures.single() is ReceiverHungUpException)
        assertTrue("asked whether it is still there", "GetTransportInfo" in renderer.actions)
    }

    @Test
    fun `slow TCP drain during leading silence does not double-count latency`() {
        val slowRenderer = FakeRenderer(slowInitialDrainMillis = 350L)
        try {
            slowRenderer.wanted = Int.MAX_VALUE
            val target = Receiver(
                id = "uuid:slow",
                name = "Slow",
                host = "127.0.0.1",
                port = 0,
                capabilities = Capabilities(),
                dlna = slowRenderer.endpoint(),
                preferredProtocol = Protocol.DLNA,
            )
            val session = DlnaSession(target, server, 44_100, log)
            // 4 s = 705 KB of leading silence, guaranteed to backpressure a small window while sleeping.
            val depth = 176_400 - 176_400 % AudioSink.FRAMES_PER_PACKET
            session.open(groupTimestamp = 0, groupLatencyFrames = depth, initialVolumeLevel = 20)

            val packet = ShortArray(AudioSink.FRAMES_PER_PACKET * 2) { 0x0202 }
            // Send packets immediately while slowRenderer sleeps 350 ms on the initial buffer.
            for (i in 0 until 60) {
                session.sendFrames(packet, AudioSink.FRAMES_PER_PACKET, i * AudioSink.FRAMES_PER_PACKET)
                Thread.sleep(8)
            }

            var bytes = ByteArray(0)
            var firstAudio = 44
            val deadline = System.nanoTime() + 5_000_000_000L
            while (System.nanoTime() < deadline) {
                bytes = synchronized(slowRenderer.fetched) { slowRenderer.fetched.toByteArray() }
                firstAudio = 44
                while (firstAudio < bytes.size && bytes[firstAudio] == 0.toByte()) firstAudio++
                if (firstAudio < bytes.size) break
                Thread.sleep(20)
            }
            val leadingSilenceBytes = firstAudio - 44
            val expectedMin = session.primeFrames * 4
            // Without the fix, the 350 ms block (~61 KB) gets added again on top of depth.
            val maxSlack = (44_100 / 10) * 4 // 100 ms slack
            assertTrue(
                "leadingSilenceBytes=$leadingSilenceBytes out of [$expectedMin, ${expectedMin + maxSlack}]",
                leadingSilenceBytes in expectedMin..(expectedMin + maxSlack),
            )
            session.close()
        } finally {
            slowRenderer.stop()
        }
    }

    @Test
    fun `a renderer that stops fetching and answering is a lost link`() {
        val failures = streamUntilTheRendererLetsGo(answersAfterwards = false)
        assertFalse(failures.single() is ReceiverHungUpException)
    }

    @Test
    fun `a different URI is left alone even when the renderer reports an error`() {
        renderer.transportStatus = "ERROR_OCCURRED"
        renderer.reportedUri = "http://other.local/track.mp3"
        val failures = streamUntilTheRendererLetsGo(answersAfterwards = true)
        assertTrue(failures.single() is ReceiverHungUpException)
        assertFalse("Stop" in renderer.actions)
    }

    @Test
    fun `external takeover ends as hung up without sending Stop`() {
        renderer.transportState = "PLAYING"
        renderer.reportedUri = "http://other.local/track.mp3"
        val failures = streamUntilTheRendererLetsGo(answersAfterwards = true)
        assertTrue(failures.single() is ReceiverHungUpException)
        assertFalse("Stop" in renderer.actions)
    }

    @Test
    fun `error status from renderer signals link loss instead of hang-up`() {
        renderer.transportState = "STOPPED"
        renderer.transportStatus = "ERROR_OCCURRED"
        val failures = streamUntilTheRendererLetsGo(answersAfterwards = true)
        assertTrue(failures.isNotEmpty())
        assertFalse(failures.any { it is ReceiverHungUpException })
    }

    @Test
    fun `secondary Range probe past zero does not drop active stream`() {
        val session = DlnaSession(receiver(), server, 44_100, log)
        renderer.wanted = Int.MAX_VALUE
        session.open(groupTimestamp = 0, groupLatencyFrames = 4_410, initialVolumeLevel = 25)

        val target = URL(session.streamUrl)
        Socket(target.host, target.port).use { probe ->
            val out = probe.getOutputStream()
            out.write(
                "GET ${target.file} HTTP/1.1\r\nHost: ${target.host}:${target.port}\r\nRange: bytes=44-\r\nConnection: close\r\n\r\n"
                    .toByteArray(),
            )
            out.flush()
            probe.getInputStream().readBytes()
        }

        val packet = ShortArray(AudioSink.FRAMES_PER_PACKET * 2) { 0x0303 }
        repeat(4) { session.sendFrames(packet, AudioSink.FRAMES_PER_PACKET, it * 352) }
        val deadline = System.nanoTime() + 5_000_000_000L
        var audioFound = false
        while (System.nanoTime() < deadline) {
            val fetched = synchronized(renderer.fetched) { renderer.fetched.toByteArray() }
            if (fetched.size > 44 && (44 until fetched.size).count { fetched[it] == 3.toByte() } >= packet.size * 2 * 4) {
                audioFound = true
                break
            }
            Thread.sleep(20)
        }
        assertTrue("primary fetch stopped after probe", audioFound)
        assertEquals(1, session.fetches)
        session.close()
        assertTrue(renderer.fetchDone.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun `large negative sync offset clamps leading silence to zero`() {
        val depth = 4_410 - 4_410 % AudioSink.FRAMES_PER_PACKET
        val session = DlnaSession(receiver(), server, 44_100, log, initialOffsetMillis = -10_000)
        renderer.wanted = Int.MAX_VALUE
        session.open(groupTimestamp = 0, groupLatencyFrames = depth, initialVolumeLevel = 25)
        assertEquals(0, session.primeFrames)

        fun packet(value: Short) = ShortArray(AudioSink.FRAMES_PER_PACKET * 2) { value }
        fun awaitEnding(value: Byte, bytes: Int): ByteArray {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (System.nanoTime() < deadline) {
                val now = synchronized(renderer.fetched) { renderer.fetched.toByteArray() }
                if (now.size >= bytes && now.takeLast(bytes).all { it == value }) return now
                Thread.sleep(10)
            }
            throw AssertionError("stream never ended in $bytes bytes of $value")
        }
        val packetBytes = AudioSink.FRAMES_PER_PACKET * 4

        session.sendFrames(packet(0x0101), AudioSink.FRAMES_PER_PACKET, 0)
        val initial = awaitEnding(1, packetBytes)
        assertEquals("RIFF", String(initial, 0, 4, Charsets.US_ASCII))
        assertTrue(initial.size < 44 + depth * 4 + packetBytes)

        // Resetting offset to 0 must shift by the clamped depth only, not the unclamped 10s request.
        session.offsetMillis = 0
        session.sendFrames(packet(0x0202), AudioSink.FRAMES_PER_PACKET, AudioSink.FRAMES_PER_PACKET)
        val shifted = awaitEnding(2, packetBytes)
        assertEquals(depth * 4, shifted.size - initial.size - packetBytes)

        session.close()
        assertTrue(renderer.fetchDone.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun `a fetch that recovers during the transport check keeps playing`() {
        val checking = CountDownLatch(1)
        val resume = CountDownLatch(1)
        renderer.beforeTransportInfo = {
            checking.countDown()
            resume.await(3, TimeUnit.SECONDS)
        }
        renderer.wanted = 1000
        renderer.transportState = "PLAYING"
        val failures = CopyOnWriteArrayList<Throwable>()
        val pcm = ShortArray(352 * 2)
        DlnaSession(receiver(), server, 44_100, log, onLinkFailure = { failures += it }, fetchGraceMillis = 200).use { session ->
            session.open(0, 4410, 10)
            for (i in 1..400) {
                session.sendFrames(pcm, 352, session.nextTimestamp)
                if (checking.await(8, TimeUnit.MILLISECONDS)) break
            }
            assertEquals(0L, checking.count)
            URL(renderer.uri!!).openConnection().apply { readTimeout = 3000 }.getInputStream().use { input ->
                assertEquals(1000, input.readNBytes(1000).size)
                resume.countDown()
                repeat(50) {
                    session.sendFrames(pcm, 352, session.nextTimestamp)
                    Thread.sleep(8)
                }
                assertEquals(20000, input.readNBytes(20000).size)
                assertTrue("Recovered stream reported $failures", failures.isEmpty())
            }
        }
    }

    /** Fetches the leading silence only, then closes the stream, as one told to play something else does. */
    private fun streamUntilTheRendererLetsGo(answersAfterwards: Boolean): List<Throwable> {
        val failures = CopyOnWriteArrayList<Throwable>()
        val session = DlnaSession(receiver(), server, 44_100, log, onLinkFailure = { failures += it }, fetchGraceMillis = 200)
        renderer.wanted = 1_000
        session.open(groupTimestamp = 0, groupLatencyFrames = 4_410, initialVolumeLevel = 10)
        assertTrue(renderer.fetchDone.await(2, TimeUnit.SECONDS))
        if (!answersAfterwards) renderer.stop()

        val pcm = ShortArray(352 * 2)
        val deadline = System.nanoTime() + 5_000_000_000L
        while (failures.isEmpty() && System.nanoTime() < deadline) {
            session.sendFrames(pcm, 352, session.nextTimestamp)
            Thread.sleep(8)
        }
        session.close()
        return failures
    }
}
