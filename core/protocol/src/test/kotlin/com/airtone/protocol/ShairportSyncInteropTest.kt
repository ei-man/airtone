package com.airtone.protocol

import com.airtone.log.ProtocolLog
import com.airtone.model.Receiver
import com.airtone.model.ReceiverHungUpException
import com.airtone.model.RtpClock
import com.airtone.model.TxtRecordParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Streams a tone to shairport-sync in Docker and checks the tone comes out of
 * its decoder: the one test that proves a receiver *plays* what AirTone sends.
 * Also checks how it drops a sender another device takes the speaker from.
 *
 * shairport-sync is lenient, so this says nothing about stricter receivers.
 * AirPlay 1 only: the image's AirPlay 2 needs PTP. The ALAC is escape frames
 * ([UncompressedAlacEncoder]).
 *
 * Skipped unless `AIRTONE_SHAIRPORT` is set; needs Docker. Host networking: on
 * Docker's bridge a default-deny firewall drops the clock queries.
 *
 * ```
 * AIRTONE_SHAIRPORT=1 ./gradlew :core:protocol:test --tests '*ShairportSyncInteropTest' --rerun
 * ```
 */
class ShairportSyncInteropTest {

    @Test
    fun aToneSentOverAirPlay1ComesOutOfTheDecoder() = assertToneComesOut(SHAIRPORT_TXT)

    /** Advertised as RSA-only, so the stream goes out AES-encrypted. */
    @Test
    fun anRsaEncryptedToneComesOutOfTheDecoder() = assertToneComesOut(SHAIRPORT_TXT + ("et" to "1"))


    /**
     * Another sender taking the speaker over closes our connection, the same
     * as Sonos does over AirPlay 2: the session ends as hung up, which the
     * group lets go rather than taking back.
     */
    @Test
    fun aSenderTakingOverEndsTheSessionAsHungUp() = withShairport(SESSION_INTERRUPTIBLE) { receiver, _, log ->
        val failures = CopyOnWriteArrayList<Throwable>()
        val ours = session(receiver, log, failures, LinkTimings(keepAliveIntervalMillis = 200, rtspReadTimeoutMillis = 2_000))
        val theirs = session(receiver, log, CopyOnWriteArrayList())
        try {
            ours.open(groupTimestamp = { START_TIMESTAMP }, groupLatencyFrames = DEPTH_FRAMES, initialVolumeLevel = 20)
            streamTone(ours, seconds = 1)
            theirs.open(groupTimestamp = { START_TIMESTAMP }, groupLatencyFrames = DEPTH_FRAMES, initialVolumeLevel = 20)
            val deadline = System.currentTimeMillis() + 5_000
            while (failures.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(50)
            assertTrue("ended with $failures", failures.singleOrNull() is ReceiverHungUpException)
        } finally {
            theirs.close()
            ours.close()
        }
    }

    private fun assertToneComesOut(txt: Map<String, String>) = withShairport(txt = txt) { receiver, pcm, log ->
        val failures = CopyOnWriteArrayList<Throwable>()
        val session = session(receiver, log, failures)
        try {
            // Full volume, so the tone comes out at the level it went in.
            session.open(groupTimestamp = { START_TIMESTAMP }, groupLatencyFrames = DEPTH_FRAMES, initialVolumeLevel = 100)
            streamTone(session, seconds = TONE_SECONDS)
            // The receiver is still playing the last buffer depth of it.
            Thread.sleep(session.targetLatencyFrames * 1000L / SAMPLE_RATE + 500)
        } finally {
            session.close()
        }
        assertTrue("link failed: $failures", failures.isEmpty())
        assertTrue("the receiver never queried our clock", session.timingRequests > 0)

        val left = leftChannel(pcm())
        val loud = left.indices.filter { abs(left[it]) > AMPLITUDE / 2 }
        assertTrue("no tone came out of the decoder", loud.isNotEmpty())

        // The middle second of what played, clear of the fade in and out.
        val playedSeconds = (loud.last() - loud.first()).toDouble() / SAMPLE_RATE
        assertTrue("played ${"%.2f".format(playedSeconds)} s of a $TONE_SECONDS s tone", playedSeconds > TONE_SECONDS - 1)
        val middle = (loud.first() + loud.last()) / 2
        val second = left.copyOfRange(middle - SAMPLE_RATE / 2, middle + SAMPLE_RATE / 2)
        val crossings = second.toList().zipWithNext().count { (a, b) -> (a < 0) != (b < 0) }
        assertEquals("frequency", TONE_HZ.toDouble(), crossings / 2.0, 3.0)
        val peak = second.maxOf { abs(it) }
        assertEquals("level", AMPLITUDE, peak.toDouble(), AMPLITUDE * 0.1)
    }

    private fun session(
        receiver: Receiver,
        log: ProtocolLog,
        failures: MutableList<Throwable>,
        linkTimings: LinkTimings = LinkTimings(),
    ) = RaopSession(
        receiver = receiver,
        log = log,
        onLinkFailure = { failures += it },
        encoderFactory = { _ -> UncompressedAlacEncoder() },
        linkTimings = linkTimings,
    )

    /**
     * Runs [block] against a fresh shairport-sync, configured with [extraConf].
     * `pcm()` is what its decoder has put out, complete once [block] returns.
     */
    private fun withShairport(
        extraConf: String = "",
        txt: Map<String, String> = SHAIRPORT_TXT,
        block: (Receiver, pcm: () -> ByteArray, ProtocolLog) -> Unit,
    ) {
        assumeTrue("set AIRTONE_SHAIRPORT to run", System.getenv("AIRTONE_SHAIRPORT") != null)

        val dir = Files.createTempDirectory("shairport-interop").toFile()
        val rtspPort = freePort()
        val name = "airtone-interop-$rtspPort"
        File(dir, "shairport-sync.conf").writeText(
            """
            general = {
              name = "AirTone interop";
              port = $rtspPort;
              udp_port_base = ${rtspPort + 1};
              udp_port_range = 10;
              output_backend = "stdout";
            };
            """.trimIndent() + "\n" + extraConf,
        )

        val pcm = ByteArrayOutputStream()
        val receiverLog = File(dir, "shairport-sync.log")
        val container = ProcessBuilder(
            "docker", "run", "--rm", "--name", name, "--network", "host",
            "-v", "${dir.absolutePath}:/conf:ro", "--entrypoint", "sh", IMAGE, "-c", START,
        ).redirectError(receiverLog).start()
        val reader = thread(isDaemon = true) { container.inputStream.copyTo(pcm) }

        val log = ProtocolLog(dir)
        var stopped = false
        fun stop() {
            if (stopped) return
            stopped = true
            ProcessBuilder("docker", "stop", "-t", "1", name).start().waitFor(20, TimeUnit.SECONDS)
            container.waitFor(20, TimeUnit.SECONDS)
            reader.join(5_000)
        }
        try {
            awaitAdvertised(receiverLog)
            val receiver = Receiver(
                id = "AABBCCDDEEFF@AirTone interop", name = "AirTone interop",
                host = "127.0.0.1", port = rtspPort,
                capabilities = TxtRecordParser.parse(txt),
            )
            block(receiver, { stop(); pcm.toByteArray() }, log)
        } catch (e: AssertionError) {
            throw AssertionError("${e.message}; see ${receiverLog.path}", e)
        } finally {
            stop()
            log.close()
        }
    }

    private fun streamTone(session: RaopSession, seconds: Int) {
        val pcm = ShortArray(RaopPackets.FRAMES_PER_PACKET * 2)
        val packets = seconds * SAMPLE_RATE / RaopPackets.FRAMES_PER_PACKET
        val start = System.nanoTime()
        var phase = 0.0
        for (n in 0 until packets) {
            for (f in 0 until RaopPackets.FRAMES_PER_PACKET) {
                val v = (AMPLITUDE * sin(phase)).toInt().toShort()
                pcm[2 * f] = v
                pcm[2 * f + 1] = v
                phase += 2 * PI * TONE_HZ / SAMPLE_RATE
            }
            session.sendFrames(pcm, RaopPackets.FRAMES_PER_PACKET, session.nextTimestamp)
            // Paced at real time, as capture would be.
            val due = start + (n + 1) * RaopPackets.FRAMES_PER_PACKET * 1_000_000_000L / SAMPLE_RATE
            val wait = due - System.nanoTime()
            if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
        }
    }

    private fun leftChannel(bytes: ByteArray): IntArray {
        val samples = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return IntArray(samples.remaining() / 2) { samples.get(it * 2).toInt() }
    }

    /**
     * Waits for shairport-sync to finish registering with avahi. It listens
     * before that, but asserts in avahi if a connection arrives first.
     */
    private fun awaitAdvertised(receiverLog: File) {
        val deadline = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < deadline) {
            if (receiverLog.readText().contains("successfully added")) return
            Thread.sleep(100)
        }
        throw AssertionError("shairport-sync never came up:\n${receiverLog.readText()}")
    }

    /** A free TCP port with the ten after it for the receiver's UDP; good enough for a test. */
    private fun freePort(): Int = java.net.ServerSocket(0).use { it.localPort }.coerceAtMost(65_000)

    private companion object {
        const val IMAGE =
            "mikebrady/shairport-sync:5.6-classic@sha256:8caaba5438236f9e6d3e4c3d87c638cfa8867794d51f86ad70ef90b0fc140751"
        const val SAMPLE_RATE = 44_100
        const val TONE_HZ = 440
        const val TONE_SECONDS = 6
        const val AMPLITUDE = 0.3 * 32767

        /**
         * The image's start-up with only audio on stdout: dbus, avahi, then
         * shairport-sync. Avahi stays on loopback under its own name, publishing
         * no addresses, so it doesn't collide with the host's.
         */
        const val START =
            "sed -i -e 's/^#*allow-interfaces=.*/allow-interfaces=lo/' " +
                "-e 's/^#*host-name=.*/host-name=airtone-interop/' " +
                "-e 's/^#*publish-addresses=.*/publish-addresses=no/' /etc/avahi/avahi-daemon.conf; " +
                "dbus-uuidgen --ensure; dbus-daemon --system; avahi-daemon --daemonize --no-chroot >&2; " +
                "while [ ! -f /var/run/avahi-daemon/pid ]; do sleep 0.1; done; " +
                "exec shairport-sync -c /conf/shairport-sync.conf -vv"

        /** Off by default: a second sender is turned away instead. */
        const val SESSION_INTERRUPTIBLE = "sessioncontrol = { allow_session_interruption = \"yes\"; };"

        /** What shairport-sync advertises for AirPlay 1. */
        val SHAIRPORT_TXT = mapOf(
            "cn" to "0,1", "ch" to "2", "et" to "0,1", "md" to "0,1,2", "sr" to "44100",
            "ss" to "16", "tp" to "UDP", "vn" to "3", "vs" to "366.0", "am" to "ShairportSync",
        )
    }
}

/** Near the signed wrap, where a widening bug would show. */
private const val START_TIMESTAMP = Int.MAX_VALUE - 10 * RaopPackets.FRAMES_PER_PACKET

/** Half a second at 44.1 kHz, in whole packets. */
private val DEPTH_FRAMES = RtpClock.alignDown(22_050)
