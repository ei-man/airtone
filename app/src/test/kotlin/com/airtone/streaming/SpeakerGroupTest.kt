package com.airtone.streaming

import com.airtone.log.ProtocolLog
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus.Stage
import com.airtone.model.ReconnectWindow
import com.airtone.model.SessionState
import com.airtone.protocol.FakeRaopReceiver
import com.airtone.protocol.LinkTimings
import com.airtone.protocol.RaopSession
import com.airtone.protocol.RtpClock
import com.airtone.protocol.SinkGroup
import com.airtone.protocol.UncompressedAlacEncoder
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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

    private val log = ProtocolLog(Files.createTempDirectory("speaker-group-test").toFile())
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

    private val speakers by lazy {
        SpeakerGroup(
            group = group,
            open = { receiver, handshake ->
                RaopSession(
                    receiver = receiver,
                    log = log,
                    onLinkFailure = handshake.onLinkLost,
                    encoderFactory = { UncompressedAlacEncoder() },
                    linkTimings = LinkTimings(keepAliveIntervalMillis = 100, rtspReadTimeoutMillis = 300),
                ).also { it.open(handshake.groupTimestamp, handshake.groupLatencyFrames, handshake.volumeLevel) }
            },
            resolve = { it },
            explain = { receiver, cause -> Stage.Failed("${receiver.displayName} failed", cause.toString()) },
            reconnectWindow = { window },
            levelOf = { id -> levels.map { it[id] ?: 50 }.distinctUntilChanged() },
            onEmpty = { ended.set(it) },
            log = {},
            now = { System.nanoTime() / 1_000_000 },
        )
    }

    @After
    fun tearDown() {
        speakers.close()
        pumping = false
        pump.join()
        fakes.forEach { it.close() }
        log.close()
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
    fun `a speaker starts at its remembered level and follows the slider`() {
        val fake = fake()
        levels.value = mapOf(fake.receiver.id to 30)
        speakers.add(fake.receiver)
        eventually { stageOf(fake) == Stage.Streaming }
        // Level 30 is -21 dB.
        assertEquals(listOf("volume: -21.000000"), volumes(fake))

        levels.value = mapOf(fake.receiver.id to 100)

        eventually { volumes(fake).lastOrNull() == "volume: 0.000000" }
    }

    // -- helpers ---------------------------------------------------------------

    private fun fake() = FakeRaopReceiver().also { fakes += it }

    /** A speaker whose port refuses connections, as one switched off does. */
    private fun deadReceiver(): Receiver {
        val port = ServerSocket(0).use { it.localPort }
        return fake().receiver.copy(id = "000000000000@Off", name = "Off", port = port)
    }

    private fun member(fake: FakeRaopReceiver) = speakers.members.value.first { it.receiver.id == fake.receiver.id }

    private fun stageOf(fake: FakeRaopReceiver): Stage? =
        speakers.members.value.firstOrNull { it.receiver.id == fake.receiver.id }?.stage

    private fun volumes(fake: FakeRaopReceiver): List<String> =
        fake.requests.filter { it.method == "SET_PARAMETER" && it.text.startsWith("volume:") }.map { it.text.trim() }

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
