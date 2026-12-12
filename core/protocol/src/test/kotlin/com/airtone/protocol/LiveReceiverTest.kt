package com.airtone.protocol

import com.airtone.log.ProtocolLog
import com.airtone.model.AirPlayVersion
import com.airtone.model.Receiver
import com.airtone.model.RtpClock
import com.airtone.model.TxtRecordParser
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Streams a quiet tone to a real receiver and changes its volume mid-stream.
 * Skipped unless `AIRTONE_LIVE_RECEIVER` names one, so `./gradlew test` never
 * makes a noise. The desktop's firewall must let the receiver's UDP in -- its
 * clock queries -- or SETUP stalls and the test says nothing useful.
 *
 * AIRTONE_LIVE_RECEIVER  host or IP address
 * AIRTONE_LIVE_TXT       its `_raop._tcp` TXT as k=v;k=v (defaults to an AirPlay 2 AVR's)
 * AIRTONE_LIVE_VERSION   AUTOMATIC, AIRPLAY_2 (default) or AIRPLAY_1
 * AIRTONE_LIVE_SECONDS   how long to play (default 40)
 * AIRTONE_LIVE_LEVELS    volume levels in turn (default 10,16,10)
 * AIRTONE_LIVE_LOG       directory for the protocol log
 * AIRTONE_LIVE_ALAC_FRAMES  replay compressed ALAC frames from this file
 *                         ([u16 BE length][frame]...) instead of escape frames,
 *                         to send what the phone's native encoder sends
 */
class LiveReceiverTest {

    @Test
    fun streamsAndChangesVolume() {
        val host = System.getenv("AIRTONE_LIVE_RECEIVER")
        assumeTrue("set AIRTONE_LIVE_RECEIVER to run", host != null)

        val txt = (System.getenv("AIRTONE_LIVE_TXT") ?: DENON_TXT).split(';')
            .associate { it.substringBefore('=') to it.substringAfter('=') }
        val version = AirPlayVersion.fromName(System.getenv("AIRTONE_LIVE_VERSION") ?: "AIRPLAY_2")
        val seconds = System.getenv("AIRTONE_LIVE_SECONDS")?.toIntOrNull() ?: 40
        val levels = (System.getenv("AIRTONE_LIVE_LEVELS") ?: "10,16,10").split(',')
            .map { it.trim().toInt().coerceIn(0, 100) }
        val logDir = File(System.getenv("AIRTONE_LIVE_LOG") ?: System.getProperty("java.io.tmpdir"))

        val log = ProtocolLog(logDir)
        val failures = mutableListOf<Throwable>()
        val receiver = Receiver(
            id = "live@$host", name = "live $host", host = host!!, port = 7000,
            capabilities = TxtRecordParser.parse(txt),
        )
        val session = RaopSession.open(receiver, version, { START_TIMESTAMP }, DEPTH_FRAMES, levels.first(), log) { airPlay2 ->
            RaopSession(
                receiver = receiver,
                log = log,
                airPlay2 = airPlay2,
                encoderFactory = { _ ->
                    System.getenv("AIRTONE_LIVE_ALAC_FRAMES")?.let { RecordedAlacEncoder(File(it)) } ?: UncompressedAlacEncoder()
                },
                onLinkFailure = { synchronized(failures) { failures += it } },
            )
        }
        try {

            val pcm = ShortArray(RaopPackets.FRAMES_PER_PACKET * 2)
            val packets = seconds * 44_100 / RaopPackets.FRAMES_PER_PACKET
            val start = System.nanoTime()
            var phase = 0.0
            for (n in 0 until packets) {
                for (f in 0 until RaopPackets.FRAMES_PER_PACKET) {
                    val v = (AMPLITUDE * sin(phase)).toInt().toShort()
                    pcm[2 * f] = v; pcm[2 * f + 1] = v
                    phase += 2 * PI * 440 / 44_100
                }
                session.sendFrames(pcm, RaopPackets.FRAMES_PER_PACKET, session.nextTimestamp)

                val step = n * levels.size / packets
                if (step > 0 && (n - 1) * levels.size / packets != step) session.setVolumeLevel(levels[step])

                val due = start + (n + 1) * RaopPackets.FRAMES_PER_PACKET * 1_000_000_000L / 44_100
                val wait = due - System.nanoTime()
                if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
            }
        } finally {
            session.close()
            log.close()
        }

        val expected = if (version == AirPlayVersion.AIRPLAY_1) 1 else 2
        if (version != AirPlayVersion.AUTOMATIC) assertEquals(expected, session.protocolVersion)
        assertTrue("receiver never queried our clock", session.timingRequests > 0)
        assertTrue("link failed: $failures", failures.isEmpty())
    }

    private companion object {
        const val AMPLITUDE = 0.05 * 32767
        const val DENON_TXT = "cn=0,1;da=true;et=0,4;ft=0x445F8A00,0x801C340;md=0,1,2;" +
            "am=Denon AVC-X3800H;sf=0x4;tp=UDP;vn=65537;vs=366.0"
    }
}

/** Replays pre-encoded ALAC frames in a loop, ignoring its input. */
private class RecordedAlacEncoder(file: File) : PayloadEncoder {
    private val frames: List<ByteArray> = file.readBytes().let { data ->
        val out = ArrayList<ByteArray>()
        var i = 0
        while (i + 2 <= data.size) {
            val n = ((data[i].toInt() and 0xff) shl 8) or (data[i + 1].toInt() and 0xff)
            out += data.copyOfRange(i + 2, i + 2 + n)
            i += 2 + n
        }
        out
    }
    private var next = 0

    override val maxPayloadBytes = frames.maxOf { it.size }
    override val sdpAttributes = UncompressedAlacEncoder().sdpAttributes

    override fun encode(input: ShortArray, frames: Int, output: ByteArray): Int {
        val frame = this.frames[next++ % this.frames.size]
        frame.copyInto(output)
        return frame.size
    }

    override fun close() = Unit
}

/** Near the signed wrap, where a widening bug would show. */
private const val START_TIMESTAMP = Int.MAX_VALUE - 10 * RaopPackets.FRAMES_PER_PACKET

/** Half a second at 44.1 kHz, in whole packets. */
private val DEPTH_FRAMES = RtpClock.alignDown(22_050)
