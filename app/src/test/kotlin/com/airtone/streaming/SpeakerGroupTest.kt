package com.airtone.streaming

import com.airtone.audio.SinkGroup
import com.airtone.discovery.MdnsRaopDiscovery
import com.airtone.discovery.MdnsService
import com.airtone.discovery.MergedDiscovery
import com.airtone.discovery.SsdpDiscovery
import com.airtone.dlna.DlnaSession
import com.airtone.dlna.LiveWavServer
import com.airtone.log.ProtocolLog
import com.airtone.model.Capabilities
import com.airtone.model.DlnaEndpoint
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus.Stage
import com.airtone.model.ReconnectWindow
import com.airtone.model.RtpClock
import com.airtone.model.SessionState
import com.airtone.protocol.FakeRaopReceiver
import com.airtone.protocol.LinkTimings
import com.airtone.protocol.RaopSession
import com.airtone.protocol.UncompressedAlacEncoder
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Several speakers in one session, the way the phone plays to them: a real
 * [SpeakerGroup] and real AirPlay sessions against [FakeRaopReceiver]s on
 * loopback, fed by a clock that ticks at the audio rate.
 *
 * What it checks is what a listener would notice: speakers playing the same
 * timeline, one failing or dropping out without the others stopping, coming
 * back by itself, giving up after the window, and following its volume.
 */
class SpeakerGroupTest {

    @Volatile private var resolved: Receiver? = null

    private val log = ProtocolLog(Files.createTempDirectory("speaker-group-test").toFile())
    private val offline = Socket()
    private val fakes = mutableListOf<FakeRaopReceiver>()

    private val group = SinkGroup(sampleRate = 44_100, latencyFrames = DEPTH_FRAMES, startTimestamp = Int.MAX_VALUE - 50 * 352)

    @Volatile private var pumping = true

    /** The capture: one packet every 8 ms, near real time at 44.1 kHz. */
    private val pump = thread(name = "test-pump", isDaemon = true) {
        val pcm = ShortArray(352 * 2) { (it * 31).toShort() }
        while (pumping) {
            group.emit(pcm)
            Thread.sleep(8)
        }
    }

    private val levels = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val ended = AtomicReference<SessionState?>(null)
    private var window = ReconnectWindow(60)

    private var wavServer: LiveWavServer? = null

    private val speakers by lazy { newGroup() }

    private fun newGroup() =
        SpeakerGroup(
            group = group,
            open = { receiver, handshake ->
                if (receiver.protocol == Protocol.DLNA) {
                    val server = wavServer ?: LiveWavServer().also { wavServer = it }
                    DlnaSession(
                        receiver = receiver,
                        server = server,
                        sampleRate = group.sampleRate,
                        log = log,
                        onLinkFailure = handshake.onLinkLost,
                    ).also { it.open(handshake.groupTimestamp(), handshake.groupLatencyFrames, handshake.volumeLevel) }
                } else {
                    RaopSession(
                        receiver = receiver,
                        log = log,
                        onLinkFailure = handshake.onLinkLost,
                        encoderFactory = { UncompressedAlacEncoder() },
                        linkTimings = LinkTimings(keepAliveIntervalMillis = 100, rtspReadTimeoutMillis = 300),
                    ).also { it.open(handshake.groupTimestamp, handshake.groupLatencyFrames, handshake.volumeLevel) }
                }
            },
            resolve = { resolved ?: it },
            explain = { receiver, cause -> Stage.Failed("${receiver.displayName} failed", cause.toString()) },
            reconnectWindow = { window },
            levelOf = { receiver -> levels.map { receiver.savedValue(it) ?: 50 }.distinctUntilChanged() },
            onEmpty = { ended.set(it) },
            log = {},
            now = { System.nanoTime() / 1_000_000 },
        )

    @After
    fun tearDown() {
        speakers.close { wavServer?.close() }
        pumping = false
        pump.join()
        offline.close()
        fakes.forEach { it.close() }
        log.close()
    }

    @Test
    fun `a busy speaker skips obsolete source names and ends on the latest one`() {
        val fake = fake()
        speakers.add(fake.receiver)
        eventually { stageOf(fake) == Stage.Streaming }
        val release = CountDownLatch(1)
        fake.onMethod = { method ->
            if (method == "SET_PARAMETER") release.await(200, TimeUnit.MILLISECONDS)
        }
        fun titles() = fake.requests.filter { "Source-" in it.text }
        speakers.setSourceName("Source-first")
        eventually { titles().isNotEmpty() }
        repeat(20) { speakers.setSourceName("Source-obsolete-$it") }
        speakers.setSourceName("Source-current")
        Thread.sleep(60)
        release.countDown()
        eventually { titles().any { "Source-current" in it.text } }
        Thread.sleep(100)
        assertTrue("outdated metadata reached the speaker", titles().none { "obsolete" in it.text })
        assertTrue("Source-current" in titles().last().text)
    }

    @Test
    fun `a reconnect discards an unsaved second of DLNA delay`() {
        FakeDlnaRenderer().use { renderer ->
            val receiver = renderer.receiver
            speakers.add(receiver)
            eventually { renderer.nonZeroAudioBytes() > 0 }
            speakers.setDlnaOffset(receiver.id, 1000)
            eventually { renderer.fetchedSize() > 44_100 * 4 }
            speakers.networkLost("roam")
            eventually { speakers.members.value.single().reconnects == 1 }
            eventually { renderer.nonZeroAudioBytes() > 20_000 }
            assertTrue("extra second of silence", renderer.silentBytes() < 44_100 * 4)
            speakers.remove(receiver.id)
            eventually { ended.get() == SessionState.Idle }
        }
    }

    @Test
    fun `a DLNA speaker keeps its volume controls and can be removed after AirPlay appears`() {
        FakeDlnaRenderer().use { renderer ->
            val start = renderer.receiver.withProtocol(null)
            speakers.add(start)
            eventually { stageOf(start) == Stage.Streaming }
            val merged = start.copy(id = "000000000001@Room", port = 7000, capabilities = fake().receiver.capabilities)
            resolved = merged
            speakers.networkLost("roam")
            eventually { speakers.members.value.single().reconnects == 1 }
            val member = speakers.members.value.single().receiver
            assertEquals(start.id, member.id)
            assertEquals(Protocol.DLNA, member.protocol)
            levels.value = mapOf(member.id to 23)
            eventually { renderer.volume == 23 }
            speakers.remove(member.id)
            eventually { ended.get() == SessionState.Idle }
        }
    }

    @Test
    fun `a slow DLNA fetch cannot revive a speaker past its reconnect deadline`() {
        window = ReconnectWindow(1)
        FakeDlnaRenderer().use { renderer ->
            speakers.add(renderer.receiver)
            eventually { stageOf(renderer.receiver) == Stage.Streaming }
            renderer.fetchDelay = 3_000L
            speakers.networkLost("roam")
            eventually { stageOf(renderer.receiver) is Stage.Reconnecting }
            eventually(timeoutMillis = 2_000) { ended.get() is SessionState.Failed }
            eventually { !renderer.playing }
            assertTrue(ended.get() is SessionState.Failed)
        }
    }

    @Test
    fun `a delayed dismissal cannot remove a retried speaker`() {
        val first = fake()
        val second = fake()
        speakers.add(first.receiver)
        eventually { stageOf(first) == Stage.Streaming }
        second.busy = true
        speakers.add(second.receiver)
        eventually { stageOf(second) is Stage.Failed }
        val failure = stageOf(second) as Stage.Failed
        second.busy = false
        speakers.add(second.receiver)
        speakers.remove(second.receiver.id, failure)
        eventually { stageOf(second) == Stage.Streaming }
    }

    @Test
    fun `a previous group cannot stop the same renderer after a restart`() {
        FakeDlnaRenderer().use { renderer ->
            val next = newGroup()
            renderer.fetchDelay = 400
            speakers.add(renderer.receiver)
            eventually { renderer.playing }
            val closed = CountDownLatch(1)
            speakers.close { closed.countDown() }
            renderer.fetchDelay = 0
            next.add(renderer.receiver)
            try {
                assertTrue(closed.await(4, TimeUnit.SECONDS))
                eventually { next.members.value.singleOrNull()?.stage == Stage.Streaming }
                assertTrue("Old Stop silenced the replacement", renderer.playing)
            } finally {
                val done = CountDownLatch(1)
                next.close { done.countDown() }
                assertTrue(done.await(3, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun `stopping during a handshake waits for the renderer to stop`() {
        FakeDlnaRenderer().use { renderer ->
            renderer.fetchDelay = 300
            speakers.add(renderer.receiver)
            eventually { renderer.playing }
            val closed = CountDownLatch(1)
            speakers.close { closed.countDown() }
            assertTrue(closed.await(3, TimeUnit.SECONDS))
            assertTrue("renderer still playing", !renderer.playing)
        }
    }

    @Test
    fun `a fresh AirPlay address is usable while DLNA search is still busy`() = runBlocking {
        val old = fake().receiver
        val mdns = MdnsRaopDiscovery(search = {
            kotlinx.coroutines.delay(100)
            listOf(MdnsService(old.id, "127.0.0.2", old.port, emptyMap()))
        })
        val dlna = SsdpDiscovery(search = { awaitCancellation() })
        val lookup = ReconnectDiscovery(MergedDiscovery(mdns, dlna)) {}
        val fresh = kotlinx.coroutines.withTimeout(2_000) { lookup.resolve(old) }
        assertEquals("127.0.0.2", fresh.host)
    }

    @Test
    fun `background search stops after the speaker comes back`() = runBlocking {
        val searching = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val discovery = SsdpDiscovery(search = {
            searching.countDown()
            try {
                awaitCancellation()
            } finally {
                stopped.countDown()
            }
        })
        val watcher = launch(Dispatchers.Default) { ReconnectDiscovery(discovery) {}.watch(speakers) }
        try {
            val fake = fake()
            speakers.add(fake.receiver)
            eventually { stageOf(fake) == Stage.Streaming }
            fake.answersRtsp = false
            assertTrue(searching.await(4, TimeUnit.SECONDS))
            fake.answersRtsp = true
            eventually { stageOf(fake) == Stage.Streaming }
            // Discovery stays warm for five seconds after the last subscriber leaves.
            assertTrue(stopped.await(8, TimeUnit.SECONDS))
            assertEquals(Stage.Streaming, stageOf(fake))
        } finally {
            watcher.cancel()
        }
    }

    @Test
    fun `two speakers play the same timeline`() {
        val first = fake()
        val second = fake()
        speakers.add(first.receiver)
        eventually { stageOf(first) == Stage.Streaming }
        speakers.add(second.receiver)
        eventually { stageOf(second) == Stage.Streaming }

        eventually { second.audioPackets.size > DEPTH_FRAMES / 352 + 20 }
        val played = second.audioPackets.map { it.timestamp }
        Thread.sleep(100)
        val heard = first.audioPackets.map { it.timestamp }.toSet()
        assertTrue(played.all { it in heard })
        assertContiguous(second)
    }

    @Test
    fun `a speaker that won't start fails alone and the other plays on`() {
        val good = fake()
        val dead = deadReceiver()
        speakers.add(good.receiver)
        speakers.add(dead)

        eventually { speakers.members.value.firstOrNull { it.receiver.id == dead.id }?.stage is Stage.Failed }
        eventually { stageOf(good) == Stage.Streaming }
        val before = good.audioPackets.size
        eventually { good.audioPackets.size > before + 20 }
        assertNull(ended.get())
    }

    @Test
    fun `a speaker that stops answering reconnects by itself`() {
        val fake = fake()
        speakers.add(fake.receiver)
        eventually { stageOf(fake) == Stage.Streaming }

        fake.answersRtsp = false
        eventually { stageOf(fake) is Stage.Reconnecting }
        fake.answersRtsp = true

        eventually { fake.methods.count { it == "RECORD" } == 2 }
        eventually { stageOf(fake) == Stage.Streaming }
        assertEquals(1, member(fake).reconnects)
        val before = fake.audioPackets.size
        eventually { fake.audioPackets.size > before + 20 }
    }

    @Test
    fun `a speaker another device takes over is let go, the other plays on`() {
        val stays = fake()
        val taken = fake()
        speakers.add(stays.receiver)
        speakers.add(taken.receiver)
        eventually { stageOf(stays) == Stage.Streaming && stageOf(taken) == Stage.Streaming }

        taken.hangUp()

        eventually { stageOf(taken) is Stage.Failed }
        Thread.sleep(500)
        assertEquals("never takes it back", 1, taken.methods.count { it == "ANNOUNCE" })
        assertEquals(Stage.Streaming, stageOf(stays))
        assertNull(ended.get())
    }

    @Test
    fun `a speaker found busy on reconnecting is let go`() {
        val fake = fake()
        speakers.add(fake.receiver)
        eventually { stageOf(fake) == Stage.Streaming }

        fake.answersRtsp = false
        eventually { stageOf(fake) is Stage.Reconnecting }
        fake.busy = true
        fake.answersRtsp = true

        eventually { stageOf(fake) is Stage.Failed }
        val attempts = fake.methods.size
        Thread.sleep(1_000)
        assertEquals("stops trying", attempts, fake.methods.size)
        assertTrue(ended.get() is SessionState.Failed)
    }

    @Test
    fun `a speaker gone past the window leaves, the other plays on`() {
        window = ReconnectWindow(1)
        val stays = fake()
        val goes = fake()
        speakers.add(stays.receiver)
        speakers.add(goes.receiver)
        eventually { stageOf(stays) == Stage.Streaming && stageOf(goes) == Stage.Streaming }

        goes.answersRtsp = false

        eventually { stageOf(goes) is Stage.Reconnecting }
        val countdown = stageOf(goes) as Stage.Reconnecting
        assertTrue("shows when it gives up", countdown.givesUpAt != null)
        eventually(timeoutMillis = 5_000) { stageOf(goes) is Stage.Failed }
        assertEquals(Stage.Streaming, stageOf(stays))
        assertNull(ended.get())
        val before = stays.audioPackets.size
        eventually { stays.audioPackets.size > before + 20 }
    }

    @Test
    fun `removing the last speaker tears it down and ends the session`() {
        val fake = fake()
        speakers.add(fake.receiver)
        eventually { stageOf(fake) == Stage.Streaming }

        speakers.remove(fake.receiver.id)

        eventually { "TEARDOWN" in fake.methods }
        eventually { ended.get() == SessionState.Idle }
        assertTrue(speakers.members.value.isEmpty())
    }

    @Test
    fun `moving to an incompatible speaker leaves the group playing`() {
        val first = fake()
        speakers.add(first.receiver)
        eventually { stageOf(first) == Stage.Streaming }
        val other = fake().receiver
        val incompatible = other.copy(capabilities = other.capabilities.copy(sampleRate = 48_000))
        speakers.moveTo(incompatible)
        // The next add runs behind the move on the group dispatcher.
        speakers.add(other)
        eventually { stageOf(other) == Stage.Streaming }
        assertEquals(Stage.Streaming, stageOf(first))
        assertNull(ended.get())
    }

    @Test
    fun `switching one speaker both ways leaves its neighbour playing and rolls back an unavailable transport`() {
        val first = fake()
        val second = fake()
        FakeDlnaRenderer().use { renderer ->
            val dual = second.receiver.copy(dlna = renderer.receiver.dlna)
            speakers.add(first.receiver)
            speakers.add(dual)
            eventually { stageOf(first) == Stage.Streaming && stageOf(second) == Stage.Streaming }
            val result = AtomicReference<Boolean>()
            speakers.switchProtocol(dual.withProtocol(Protocol.DLNA), result::set)
            eventually { result.get() == true && renderer.fetchedSize() > 0 }
            result.set(null)
            val bad = dual.copy(port = deadReceiver().port)
            speakers.switchProtocol(bad.withProtocol(Protocol.AIRPLAY), result::set)
            eventually { result.get() == false && stageOf(second) == Stage.Streaming }
            assertEquals(Protocol.DLNA, member(second).receiver.protocol)
            result.set(null)
            speakers.switchProtocol(dual.withProtocol(Protocol.AIRPLAY), result::set)
            eventually { result.get() == true && stageOf(second) == Stage.Streaming }
            assertEquals(Protocol.AIRPLAY, member(second).receiver.protocol)
            assertEquals(Stage.Streaming, stageOf(first))
            assertContiguous(first)
        }
    }

    @Test
    fun `a failed AirPlay speaker can be retried over DLNA while others play`() {
        val first = fake()
        speakers.add(first.receiver)
        eventually { stageOf(first) == Stage.Streaming }
        FakeDlnaRenderer().use { renderer ->
            val other = deadReceiver().copy(dlna = renderer.receiver.dlna, preferredProtocol = Protocol.AIRPLAY)
            speakers.add(other)
            eventually { stageOf(other) is Stage.Failed }
            speakers.add(other.withProtocol(Protocol.DLNA))
            eventually { renderer.fetchedSize() > 0 }
            assertEquals(Stage.Streaming, stageOf(first))
        }
    }

    @Test
    fun `moving to one speaker keeps it and drops the rest`() {
        val leaving = fake()
        val staying = fake()
        speakers.add(leaving.receiver)
        speakers.add(staying.receiver)
        eventually { stageOf(leaving) == Stage.Streaming && stageOf(staying) == Stage.Streaming }

        speakers.moveTo(staying.receiver)

        eventually { "TEARDOWN" in leaving.methods }
        assertEquals(listOf(staying.receiver.id), speakers.members.value.map { it.receiver.id })
        assertEquals(1, staying.methods.count { it == "RECORD" })
        assertNull(ended.get())
    }

    @Test
    fun `losing the network reconnects every speaker`() {
        val first = fake()
        val second = fake()
        speakers.add(first.receiver)
        speakers.add(second.receiver)
        eventually { stageOf(first) == Stage.Streaming && stageOf(second) == Stage.Streaming }

        speakers.networkLost("Wi-Fi network lost")

        eventually { first.methods.count { it == "RECORD" } == 2 && second.methods.count { it == "RECORD" } == 2 }
        eventually { stageOf(first) == Stage.Streaming && stageOf(second) == Stage.Streaming }
    }

    @Test
    fun `an AirPlay speaker and a DLNA speaker play together in the same group`() {
        val airplay = fake()
        val renderer = FakeDlnaRenderer()
        try {
            speakers.add(airplay.receiver)
            speakers.add(renderer.receiver)
            eventually(timeoutMillis = 5_000) {
                stageOf(airplay) == Stage.Streaming && stageOf(renderer.receiver) == Stage.Streaming
            }

            // Both receive live audio past the silence depth simultaneously.
            eventually(timeoutMillis = 5_000) {
                airplay.audioPackets.size > DEPTH_FRAMES / 352 + 20 &&
                    renderer.nonZeroAudioBytes() > 352 * 4 * 10
            }

            // AirPlay hanging up drops only AirPlay; DLNA keeps receiving audio.
            airplay.hangUp()
            eventually { stageOf(airplay) is Stage.Failed }
            assertEquals(Stage.Streaming, stageOf(renderer.receiver))
            val before = renderer.fetchedSize()
            eventually { renderer.fetchedSize() > before + 352 * 4 * 10 }
        } finally {
            speakers.remove(renderer.receiver.id)
            renderer.close()
        }
    }

    @Test
    fun `updating nicknames changes live session member names`() {
        val fake = fake()
        speakers.add(fake.receiver)
        eventually { stageOf(fake) == Stage.Streaming }

        speakers.updateNicknames(mapOf(fake.receiver.id to "Study"))
        eventually { member(fake).receiver.displayName == "Study" }

        speakers.updateNicknames(emptyMap())
        eventually { member(fake).receiver.displayName == fake.receiver.name }
    }

    @Test
    fun `reconnect deadline expires promptly even when reconnect attempts block`() {
        window = ReconnectWindow(1)
        val fake = fake()
        speakers.add(fake.receiver)
        eventually { stageOf(fake) == Stage.Streaming }

        fake.answersRtsp = false
        eventually(timeoutMillis = 5_000) { stageOf(fake) is Stage.Failed }
        assertTrue(ended.get() is SessionState.Failed)
    }

    private class FakeDlnaRenderer : AutoCloseable {
        private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val fetched = ByteArrayOutputStream()
        @Volatile private var uri: String? = null
        @Volatile private var closed = false

        val receiver = Receiver(
            id = "uuid:fake-dlna",
            name = "DLNA Speaker",
            host = "127.0.0.1",
            port = 0,
            capabilities = Capabilities(),
            dlna = DlnaEndpoint(
                udn = "uuid:fake-dlna",
                descriptionUrl = "http://127.0.0.1:${http.address.port}/desc.xml",
                avTransportUrl = "http://127.0.0.1:${http.address.port}/AVTransport",
                renderingControlUrl = "http://127.0.0.1:${http.address.port}/RenderingControl",
                model = "FakeDLNA",
                manufacturer = null,
            ),
            preferredProtocol = Protocol.DLNA,
        )

        init {
            // Otherwise the JDK client can reuse a socket the renderer is already closing.
            http.createContext("/AVTransport") { exchange ->
                val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
                val action = exchange.requestHeaders.getFirst("SOAPACTION").substringAfter('#').trim('"')
                if (action == "SetAVTransportURI") {
                    uri = Regex("<CurrentURI>(.*?)</CurrentURI>").find(body)!!.groupValues[1]
                        .replace("&amp;", "&")
                }
                if (action == "Play") {
                    synchronized(fetched) { fetched.reset() }
                    val target = uri!!
                    val delay = fetchDelay
                    playing = true
                    thread(isDaemon = true) { fetch(target, delay) }
                }
                if (action == "Stop") {
                    Thread.sleep(100)
                    playing = false
                }
                val response = "<s:Envelope><s:Body><u:${action}Response/></s:Body></s:Envelope>".toByteArray()
                exchange.responseHeaders.set("Connection", "close")
                exchange.sendResponseHeaders(200, response.size.toLong())
                exchange.responseBody.use { it.write(response) }
            }
            http.createContext("/RenderingControl") { exchange ->
                val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
                volume = Regex("<DesiredVolume>([0-9]+)</DesiredVolume>").find(body)?.groupValues?.get(1)?.toInt()
                exchange.responseHeaders.set("Connection", "close")
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.close()
            }
            http.start()
        }

        @Volatile var volume: Int? = null

        @Volatile var fetchDelay = 0L
        @Volatile var playing = false

        private fun fetch(target: String, delay: Long) {
            Thread.sleep(delay)
            runCatching {
                URL(target).openConnection().getInputStream().use { input ->
                    val buffer = ByteArray(8192)
                    while (!closed) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        synchronized(fetched) { fetched.write(buffer, 0, read) }
                    }
                }
            }
        }

        fun fetchedSize(): Int = synchronized(fetched) { fetched.size() }

        fun silentBytes(): Int = synchronized(fetched) {
            fetched.toByteArray().count { it == 0.toByte() }
        }

        fun nonZeroAudioBytes(): Int = synchronized(fetched) {
            val bytes = fetched.toByteArray()
            if (bytes.size <= 44) return 0
            (44 until bytes.size).count { bytes[it] != 0.toByte() }
        }

        override fun close() {
            closed = true
            http.stop(0)
        }
    }

    // -- helpers ---------------------------------------------------------------

    private fun fake() = FakeRaopReceiver().also { fakes += it }

    /** Reserve a port without listening. A released port can be reused by the next fake. */
    private fun deadReceiver(): Receiver {
        offline.bind(InetSocketAddress("127.0.0.1", 0))
        return fake().receiver.copy(id = "000000000000@Off", name = "Off", port = offline.localPort)
    }

    private fun member(fake: FakeRaopReceiver) = speakers.members.value.first { it.receiver.id == fake.receiver.id }

    private fun stageOf(fake: FakeRaopReceiver): Stage? = stageOf(fake.receiver)

    private fun stageOf(receiver: Receiver): Stage? =
        speakers.members.value.firstOrNull { it.receiver.id == receiver.id }?.stage

    private fun assertContiguous(fake: FakeRaopReceiver) {
        fake.audioPackets.zipWithNext().forEachIndexed { index, (a, b) ->
            assertEquals("timestamp step at $index", a.timestamp + 352, b.timestamp)
        }
    }

    private fun eventually(timeoutMillis: Long = 3_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "condition not met within $timeoutMillis ms" }
            Thread.sleep(10)
        }
    }

    private companion object {
        /** Half a second at 44.1 kHz, so the priming burst fits the fake's socket buffer. */
        val DEPTH_FRAMES = RtpClock.alignDown(22_050)
    }
}
