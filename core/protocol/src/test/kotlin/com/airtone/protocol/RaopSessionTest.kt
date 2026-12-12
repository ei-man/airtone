package com.airtone.protocol

import com.airtone.log.ProtocolLog
import com.airtone.model.AirPlayVersion
import com.airtone.model.ReceiverHungUpException
import com.airtone.model.RtpClock
import com.airtone.model.TxtRecordParser
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A real [RaopSession] against [FakeRaopReceiver] on loopback: the handshake,
 * the buffer it primes, what it does when the receiver asks for a packet
 * again, how it tells a dead link from a quiet one, and a second receiver
 * joining the first one's timeline.
 *
 * Half a second of buffer rather than the default two, so the priming burst
 * stays well inside the fake's socket buffer.
 */
class RaopSessionTest {

    private val log = ProtocolLog(Files.createTempDirectory("raop-session-test").toFile())
    private val failures = CopyOnWriteArrayList<Throwable>()
    private val opened = mutableListOf<AutoCloseable>()

    @After
    fun tearDown() {
        opened.reversed().forEach { runCatching { it.close() } }
        log.close()
    }

    @Test
    fun `spaces before SETUP ports still route the first sync to control`() {
        val fake = fake().apply { portSeparator = "; " }
        session(fake).open({ START_TIMESTAMP }, DEPTH_FRAMES, 30)
        eventually { fake.syncs.any { it.first } }
    }

    @Test
    fun `a speaker with an unusable control port cannot start playback`() {
        val fake = fake().apply { advertisedControlPort = 0 }
        val result = runCatching { session(fake).open({ START_TIMESTAMP }, DEPTH_FRAMES, 30) }
        assertTrue("Expected a failed sync", result.exceptionOrNull() is java.io.IOException)
        assertTrue(fake.audioPackets.isEmpty())
    }

    @Test
    fun `a rejected volume change leaves the last accepted level in effect`() {
        val fake = fake()
        val session = session(fake)
        session.open({ START_TIMESTAMP }, DEPTH_FRAMES, 30)
        fake.busy = true
        session.setVolumeLevel(45)
        assertEquals(30, session.volumeLevel)
        fake.busy = false
        session.setVolumeLevel(45)
        assertEquals(45, session.volumeLevel)
    }

    @Test
    fun `a session handshakes in order, primes the buffer and streams`() {
        val fake = fake()
        val session = session(fake)
        session.open(groupTimestamp = { START_TIMESTAMP }, groupLatencyFrames = DEPTH_FRAMES, initialVolumeLevel = 30)

        assertEquals(listOf("OPTIONS", "ANNOUNCE", "SETUP", "RECORD", "SET_PARAMETER", "SET_PARAMETER", "SET_PARAMETER"), fake.methods)
        // Progress first: a receiver that never gets it can accept the session and stay silent.
        val parameters = fake.requests.filter { it.method == "SET_PARAMETER" }
        assertTrue(parameters[0].text.startsWith("progress: "))
        assertEquals("application/x-dmap-tagged", parameters[1].headers["content-type"])
        // Level 30 is -21 dB, with a decimal point whatever the default locale.
        assertEquals("volume: -21.000000\r\n", parameters[2].text)

        val depth = session.targetLatencyFrames
        assertEquals(0, depth % RaopPackets.FRAMES_PER_PACKET)
        eventually { fake.syncs.isNotEmpty() }
        val sync = fake.syncs.first()
        assertTrue(sync.first)
        assertEquals(depth, sync.next - sync.nowPlaying)

        val primed = depth / RaopPackets.FRAMES_PER_PACKET
        stream(session, packets = 50)
        eventually { fake.audioPackets.size == primed + 50 }
        assertContiguous(fake.audioPackets)
        assertEquals(listOf(true) + List(primed + 49) { false }, fake.audioPackets.map { it.marker })
        assertEquals(sync.next, fake.audioPackets[primed].timestamp)

        session.close()
        eventually { fake.methods.last() == "TEARDOWN" }
    }

    @Test
    fun `a new source name reaches the speaker without a new handshake`() {
        val fake = fake()
        val session = session(fake)
        session.open(groupTimestamp = { START_TIMESTAMP }, groupLatencyFrames = DEPTH_FRAMES, initialVolumeLevel = 30)
        stream(session, packets = 10)

        session.setSourceName("Radio app")

        eventually { fake.requests.any { it.method == "SET_PARAMETER" && "Radio app" in it.text } }
        val metadata = fake.requests.last { "Radio app" in it.text }
        assertEquals("application/x-dmap-tagged", metadata.headers["content-type"])
        assertEquals(1, fake.methods.count { it == "ANNOUNCE" })
        stream(session, packets = 10)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `a resend request gets the original packet back on the control channel`() {
        val fake = fake()
        val session = session(fake)
        session.open(groupTimestamp = { START_TIMESTAMP }, groupLatencyFrames = DEPTH_FRAMES, initialVolumeLevel = 30)
        stream(session, packets = 20)
        eventually { fake.audioPackets.size >= 20 }

        val lost = fake.audioPackets[fake.audioPackets.size - 5]
        fake.requestResend(lost.sequence, 1)

        eventually { fake.resent.isNotEmpty() }
        val reply = fake.resent.single()
        assertEquals(0x80, reply[0].toInt() and 0xFF)
        assertEquals(0xD6, reply[1].toInt() and 0xFF)
        assertArrayEquals(lost.bytes, reply.copyOfRange(4, reply.size))
        // The control listener increments packetsResent on its thread after sending the UDP reply.
        eventually { session.packetsResent == 1L }
    }

    @Test
    fun `the receiver hanging up ends the session as hung up`() {
        val fake = fake()
        val session = session(fake, quick)
        session.open(groupTimestamp = { START_TIMESTAMP }, groupLatencyFrames = DEPTH_FRAMES, initialVolumeLevel = 30)

        fake.hangUp()

        eventually { failures.isNotEmpty() }
        assertTrue(failures.single() is ReceiverHungUpException)
    }

    @Test
    fun `one unanswered keep-alive is not a link failure`() {
        val fake = fake()
        val session = session(fake, quick)
        session.open(groupTimestamp = { START_TIMESTAMP }, groupLatencyFrames = DEPTH_FRAMES, initialVolumeLevel = 30)

        val before = fake.requests.size
        fake.answersRtsp = false
        eventually { fake.requests.size > before }
        fake.answersRtsp = true
        Thread.sleep(quick.keepAliveIntervalMillis * 10)

        assertTrue("link failed: $failures", failures.isEmpty())
    }

    @Test
    fun `a receiver that stops answering is a link failure`() {
        val fake = fake()
        val session = session(fake, quick)
        session.open(groupTimestamp = { START_TIMESTAMP }, groupLatencyFrames = DEPTH_FRAMES, initialVolumeLevel = 30)

        fake.answersRtsp = false

        eventually { failures.isNotEmpty() }
        assertTrue(failures.single() is ControlChannelSilentException)
    }

    @Test
    fun `a joiner primes onto the group clock and both play the same timeline`() {
        val first = fake()
        val joiner = fake()
        val leader = session(first)
        leader.open(groupTimestamp = { START_TIMESTAMP }, groupLatencyFrames = DEPTH_FRAMES, initialVolumeLevel = 30)
        val member = session(joiner)
        member.open(
            groupTimestamp = { leader.nextTimestamp },
            groupLatencyFrames = leader.targetLatencyFrames,
            initialVolumeLevel = 30,
        )
        assertEquals(leader.nextTimestamp, member.nextTimestamp)

        var timestamp = leader.nextTimestamp
        val pcm = ShortArray(RaopPackets.FRAMES_PER_PACKET * 2)
        repeat(40) {
            leader.sendFrames(pcm, RaopPackets.FRAMES_PER_PACKET, timestamp)
            member.sendFrames(pcm, RaopPackets.FRAMES_PER_PACKET, timestamp)
            timestamp += RaopPackets.FRAMES_PER_PACKET
        }

        val primed = leader.targetLatencyFrames / RaopPackets.FRAMES_PER_PACKET
        eventually { first.audioPackets.size == primed + 40 && joiner.audioPackets.size == primed + 40 }
        assertContiguous(joiner.audioPackets)
        assertEquals(first.audioPackets.takeLast(40).map { it.timestamp }, joiner.audioPackets.takeLast(40).map { it.timestamp })
        eventually { joiner.syncs.isNotEmpty() }
        assertEquals(first.syncs.first().next - first.syncs.first().nowPlaying, joiner.syncs.first().next - joiner.syncs.first().nowPlaying)
    }

    @Test
    fun `an AirPlay 2 capable receiver that turns down AirPlay 2 falls back to AirPlay 1`() {
        val fake = fake()
        val receiver = fake.receiver.copy(
            capabilities = TxtRecordParser.parse(
                mapOf(
                    "cn" to "1", "et" to "0", "tp" to "UDP", "md" to "0,1,2",
                    "ch" to "2", "sr" to "44100", "ss" to "16",
                    "ft" to "0x445F8A00,0x801C340",
                ),
            ),
        )
        val session = RaopSession.open(
            receiver = receiver,
            version = AirPlayVersion.AUTOMATIC,
            groupTimestamp = { START_TIMESTAMP },
            groupLatencyFrames = DEPTH_FRAMES,
            initialVolumeLevel = 30,
            log = log,
        ) { airPlay2 ->
            RaopSession(
                receiver = receiver,
                log = log,
                airPlay2 = airPlay2,
                onLinkFailure = { failures += it },
                encoderFactory = { _ -> UncompressedAlacEncoder() },
            )
        }.also { opened += AutoCloseable(it::close) }

        assertEquals(1, session.protocolVersion)
        assertNotNull(session.airPlay2FallbackReason)
        assertTrue(fake.requests.first { it.method == "GET" }.headers.getValue("user-agent").startsWith("AirPlay/"))
        assertTrue(fake.requests.first { it.method == "ANNOUNCE" }.headers.getValue("user-agent").startsWith("iTunes/"))
        stream(session, packets = 20)
        val primed = session.targetLatencyFrames / RaopPackets.FRAMES_PER_PACKET
        eventually { fake.audioPackets.size == primed + 20 }
        assertContiguous(fake.audioPackets)
        assertTrue(failures.isEmpty())

        session.close()
        eventually { fake.methods.last() == "TEARDOWN" }
    }

    @Test
    fun `a busy AirPlay 2 receiver fails immediately without trying AirPlay 1`() {
        val fake = fake().apply { busy = true }
        val receiver = fake.receiver.copy(
            capabilities = TxtRecordParser.parse(
                mapOf(
                    "cn" to "1", "et" to "0", "tp" to "UDP",
                    "ft" to "0x445F8A00,0x801C340",
                ),
            ),
        )

        val thrown = runCatching {
            RaopSession.open(
                receiver = receiver,
                version = AirPlayVersion.AUTOMATIC,
                groupTimestamp = { START_TIMESTAMP },
                groupLatencyFrames = DEPTH_FRAMES,
                initialVolumeLevel = 30,
                log = log,
            ) { airPlay2 ->
                RaopSession(
                    receiver = receiver,
                    log = log,
                    airPlay2 = airPlay2,
                    encoderFactory = { _ -> UncompressedAlacEncoder() },
                )
            }
        }.exceptionOrNull()

        assertTrue("expected ReceiverBusyException, got $thrown", thrown is ReceiverBusyException)
        assertEquals(listOf("GET"), fake.methods)
    }

    @Test
    fun `joiner samples group clock after handshake rather than before`() {
        val fake = fake()
        val clock = AtomicInteger(10_000)
        fake.onMethod = { method ->
            if (method == "SETUP") clock.set(20_000)
        }
        val session = session(fake)
        session.open(
            groupTimestamp = clock::get,
            groupLatencyFrames = DEPTH_FRAMES,
            initialVolumeLevel = 30,
        )

        assertEquals(20_000, session.nextTimestamp)
        eventually { fake.syncs.isNotEmpty() }
        assertEquals(20_000, fake.syncs.first().next)
    }

    @Test
    fun `AirPlay 2 timeout does not silently downgrade to AirPlay 1`() {
        val fake = fake().apply { answersRtsp = false }
        val receiver = fake.receiver.copy(
            capabilities = TxtRecordParser.parse(
                mapOf(
                    "cn" to "1", "et" to "0", "tp" to "UDP",
                    "ft" to "0x445F8A00,0x801C340",
                ),
            ),
        )

        val thrown = runCatching {
            RaopSession.open(
                receiver = receiver,
                version = AirPlayVersion.AUTOMATIC,
                groupTimestamp = { START_TIMESTAMP },
                groupLatencyFrames = DEPTH_FRAMES,
                initialVolumeLevel = 30,
                log = log,
            ) { airPlay2 ->
                RaopSession(
                    receiver = receiver,
                    log = log,
                    airPlay2 = airPlay2,
                    encoderFactory = { _ -> UncompressedAlacEncoder() },
                    linkTimings = quick,
                )
            }
        }.exceptionOrNull()

        assertTrue("expected SocketTimeoutException, got $thrown", thrown is SocketTimeoutException)
        assertEquals(listOf("GET"), fake.methods)
    }

    // -- helpers ---------------------------------------------------------------

    /** Keep-alives every 100 ms and a 200 ms reply budget. */
    private val quick = LinkTimings(keepAliveIntervalMillis = 100, rtspReadTimeoutMillis = 200)

    private fun fake() = FakeRaopReceiver().also { opened += it }

    private fun session(fake: FakeRaopReceiver, timings: LinkTimings = LinkTimings()) = RaopSession(
        receiver = fake.receiver,
        log = log,
        onLinkFailure = { failures += it },
        encoderFactory = { _ -> UncompressedAlacEncoder() },
        linkTimings = timings,
    ).also { opened += AutoCloseable(it::close) }

    private fun stream(session: RaopSession, packets: Int) {
        val pcm = ShortArray(RaopPackets.FRAMES_PER_PACKET * 2) { (it * 31).toShort() }
        repeat(packets) {
            session.sendFrames(pcm, RaopPackets.FRAMES_PER_PACKET, session.nextTimestamp)
        }
    }

    /** One packet apart in both sequence and timestamp, all the way through. */
    private fun assertContiguous(packets: List<FakeRaopReceiver.AudioPacket>) {
        packets.zipWithNext().forEachIndexed { index, (a, b) ->
            assertEquals("sequence step at $index", (a.sequence + 1) and 0xFFFF, b.sequence)
            assertEquals("timestamp step at $index", a.timestamp + RaopPackets.FRAMES_PER_PACKET, b.timestamp)
        }
    }

    private fun eventually(timeoutMillis: Long = 3_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "condition not met within $timeoutMillis ms" }
            Thread.sleep(10)
        }
    }
}

/** Near the signed wrap, where a widening bug would show. */
private const val START_TIMESTAMP = Int.MAX_VALUE - 10 * RaopPackets.FRAMES_PER_PACKET

/** Half a second at 44.1 kHz, in whole packets. */
private val DEPTH_FRAMES = RtpClock.alignDown(22_050)
