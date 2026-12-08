package com.airtone.protocol

import com.airtone.log.ProtocolLog
import com.airtone.model.AirPlayVersion
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
    fun `a session handshakes in order, primes the buffer and streams`() {
        val fake = fake()
        val session = session(fake)
        session.open(groupTimestamp = START_TIMESTAMP, groupLatencyFrames = DEPTH_FRAMES, initialVolumeLevel = 30)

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
        session.open(groupTimestamp = START_TIMESTAMP, groupLatencyFrames = DEPTH_FRAMES, initialVolumeLevel = 30)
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
        session.open(groupTimestamp = START_TIMESTAMP, groupLatencyFrames = DEPTH_FRAMES, initialVolumeLevel = 30)
        stream(session, packets = 20)
        eventually { fake.audioPackets.size >= 20 }

        val lost = fake.audioPackets[fake.audioPackets.size - 5]
        fake.requestResend(lost.sequence, 1)

        eventually { fake.resent.isNotEmpty() }
        val reply = fake.resent.single()
        assertEquals(0x80, reply[0].toInt() and 0xFF)
        assertEquals(0xD6, reply[1].toInt() and 0xFF)
        assertArrayEquals(lost.bytes, reply.copyOfRange(4, reply.size))
        eventually { session.packetsResent == 1L }
    }

    @Test
    fun `the receiver hanging up is a link failure`() {
        val fake = fake()
        val session = session(fake, quick)
        session.open(groupTimestamp = START_TIMESTAMP, groupLatencyFrames = DEPTH_FRAMES, initialVolumeLevel = 30)

        fake.hangUp()

        eventually { failures.isNotEmpty() }
        assertTrue(failures.single() is ControlChannelClosedException)
    }

    @Test
    fun `unanswered keep-alives are not a link failure while the receiver queries our clock`() {
        val fake = fake()
        val session = session(fake, quick)
        session.open(groupTimestamp = START_TIMESTAMP, groupLatencyFrames = DEPTH_FRAMES, initialVolumeLevel = 30)

        fake.answersRtsp = false
        val until = System.nanoTime() + quick.silenceTimeoutMillis * 3 * 1_000_000
        while (System.nanoTime() < until) {
            fake.queryClock()
            Thread.sleep(100)
        }

        assertTrue("the control channel never counted as degraded", session.controlChannelDegraded)
        assertTrue("link failed: $failures", failures.isEmpty())
        assertTrue(fake.timingReplies.get() > 0)
    }

    @Test
    fun `a receiver silent on every channel is a link failure`() {
        val fake = fake()
        val session = session(fake, quick)
        session.open(groupTimestamp = START_TIMESTAMP, groupLatencyFrames = DEPTH_FRAMES, initialVolumeLevel = 30)

        fake.answersRtsp = false

        eventually(timeoutMillis = 10_000) { failures.isNotEmpty() }
        assertTrue(failures.single() is ControlChannelSilentException)
    }

    @Test
    fun `a joiner primes onto the group clock and both play the same timeline`() {
        val first = fake()
        val joiner = fake()
        val leader = session(first)
        leader.open(groupTimestamp = START_TIMESTAMP, groupLatencyFrames = DEPTH_FRAMES, initialVolumeLevel = 30)
        val member = session(joiner)
        member.open(
            groupTimestamp = leader.nextTimestamp,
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

    // -- helpers ---------------------------------------------------------------

    /** Keep-alives every 100 ms, a 200 ms reply budget and one second of silence. */
    private val quick = LinkTimings(keepAliveIntervalMillis = 100, rtspReadTimeoutMillis = 200, silenceTimeoutMillis = 1_000)

    private fun fake() = FakeRaopReceiver().also { opened += it }

    private fun session(fake: FakeRaopReceiver, timings: LinkTimings = LinkTimings()) = RaopSession(
        receiver = fake.receiver,
        log = log,
        onLinkFailure = { failures += it },
        airPlayVersion = AirPlayVersion.AIRPLAY_1,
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
