package com.airtone.audio

import android.media.AudioRecord
import android.os.Process
import com.airtone.dsp.Resampler
import com.airtone.model.DriftController
import com.airtone.protocol.RaopPackets
import com.airtone.protocol.RaopSession
import com.airtone.protocol.RtpClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * Moves captured audio to the receiver: read, resample, convert, packetise.
 *
 * One thread does all of it. `AudioRecord.read` blocks until a chunk is ready,
 * which paces the whole pipeline at real time for free, and the per-chunk work
 * is far too small to need pipelining. Handing packets between threads would
 * add queues and latency for no benefit at this stage.
 *
 * Steady-state allocation is zero: every buffer is created up front.
 *
 * Sessions are *attached*, not owned. Capture has to survive a receiver going
 * away — a reconnect that stopped and restarted `AudioRecord` would need fresh
 * capture consent, which cannot be obtained without an activity, so receivers
 * are swapped underneath a capture that never stops. While nothing is attached
 * the audio is resampled and thrown away; see [framesDropped].
 *
 * It is also what owns the group clock. One counter stamps the packet that goes
 * to every receiver, so they all play the same frame at the same instant, and a
 * receiver joining later is padded up to it rather than starting a timeline of
 * its own. See [groupTimestamp].
 */
class AudioStreamer(
    private val record: AudioRecord,
    /**
     * The session that anchors the group clock. Must already be `open()`ed: the
     * streamer adopts its post-prime timestamp and its negotiated depth as the
     * group's, and every later receiver joins against those.
     */
    firstSink: RaopSession,
    private val captureSampleRate: Int,
    val outputSampleRate: Int,
    private val onError: (Throwable) -> Unit = {},
    private val log: (String) -> Unit = {},
) {

    private val channels = SystemAudioCapture.CHANNELS
    private val framesPerChunk = SystemAudioCapture.framesPerChunk(captureSampleRate)
    private val nominalRatio = outputSampleRate.toDouble() / captureSampleRate.toDouble()

    /**
     * MEDIUM, not BEST, and the reason is arithmetic rather than taste.
     *
     * MEDIUM resamples at ~120 dB SNR for roughly a third of BEST's CPU. The
     * output path is 16-bit — ALAC and L16 both — and 16-bit carries about
     * 98 dB, so BEST's extra ~25 dB lands below the noise floor of the format
     * we then quantise into. It is not a quality we are choosing to give up; it
     * is one the wire cannot represent either way.
     *
     * What it buys is battery, which is a stated requirement: resampling was
     * measured dominating this app's CPU at 37-40% of one core on a Pixel 8
     * Pro, and it is the one cost that does not change with the number of
     * receivers, so it is the largest single lever there is.
     *
     * Drop to FASTEST only under thermal pressure — at ~97 dB it is the first
     * setting that is genuinely inside 16-bit and would be audible.
     */
    private val resampler = Resampler(channels = channels, quality = Resampler.Quality.MEDIUM)

    /**
     * Holds the resampler's output rate at exactly [outputSampleRate] against
     * the monotonic clock, which is the same clock the SYNC packets anchor to.
     * Exposed so the stats view and the health log can read the lock quality
     * without re-deriving it.
     */
    val drift = DriftController(
        outputSampleRate = outputSampleRate,
        nominalRatio = nominalRatio,
    )

    private var ratio = nominalRatio

    private val captureBuffer = FloatArray(framesPerChunk * channels)
    private val inputBuffer: ByteBuffer = directFloats(framesPerChunk * channels)

    // Output can exceed input*ratio slightly as the sinc filter drains.
    private val outputFrameCapacity = (framesPerChunk * nominalRatio).toInt() + 64
    private val outputBuffer: ByteBuffer = directFloats(outputFrameCapacity * channels)

    private val packetSamples = RaopPackets.FRAMES_PER_PACKET * channels
    private val pending = ShortArray(packetSamples * 8)
    private var pendingCount = 0

    @Volatile private var running = false
    private var worker: Thread? = null

    /**
     * Where packets go.
     *
     * An `Array`, not a `List`, and read with [Array.indices]: `for (x in
     * someList)` allocates an iterator on every packet, which at ~125 packets a
     * second defeats the property this whole pipeline is built around, whereas
     * an indexed array walk allocates nothing. Replaced wholesale on a join or
     * a departure, never mutated in place, and every access — read or write —
     * is under [sinkLock].
     */
    private var sinks: Array<RaopSession> = arrayOf(firstSink)

    /** Guards [sinks] and [groupTimestamp] together; they are one fact, not two. */
    private val sinkLock = Any()

    /**
     * The RTP time the group's next packet will carry.
     *
     * There is one counter for the whole group. Every receiver is sent the same
     * packet with the same timestamp, so every receiver plays it at the same
     * instant — which is the entire mechanism by which two speakers in one room
     * stay in step. It is adopted from the first sink, which primed itself to
     * exactly this value, and advances by one packet for every packet assembled
     * from here on.
     *
     * Written on the audio thread under [sinkLock] and read unlocked by the
     * service when a receiver is about to join, hence volatile. A joiner reads
     * it, catches up to roughly there, and then takes the lock to finish; see
     * [addSink].
     */
    @Volatile var groupTimestamp: Int = firstSink.nextTimestamp
        private set

    /**
     * The buffer depth every member of the group holds, in frames — always a
     * whole number of packets, negotiated once by the first sink.
     *
     * Group-wide rather than per receiver by construction: the depth is the gap
     * between the newest frame sent and the frame SYNC says to play, so two
     * receivers holding different depths would be told to play the same frame
     * at different instants, which is an echo.
     */
    val groupLatencyFrames: Int = firstSink.targetLatencyFrames

    /** Frames captured, for diagnostics. */
    @Volatile var framesCaptured: Long = 0L
        private set

    /**
     * Frames produced while **no receiver at all** was attached — audio the
     * listener will never hear. The honest measure of what a total outage cost.
     *
     * Not a per-receiver figure. One speaker dropping out of a group of three
     * costs that speaker frames and the others nothing, so that accounting is
     * the service's to do, by differencing [groupTimestamp] across the gap.
     *
     * There is deliberately no attempt to buffer this and catch up afterwards.
     * The source is live system audio; replaying eight seconds of it late would
     * put the phone and the speaker permanently out of step, which is worse than
     * the gap it papers over.
     */
    @Volatile var framesDropped: Long = 0L
        private set

    private var inputFramesTotal = 0L
    private var outputFramesTotal = 0L

    fun start() {
        check(!running) { "already started" }
        running = true
        record.startRecording()
        worker = thread(name = "airtone-audio") {
            // Audio threads must outrank normal work or a busy UI causes
            // dropouts; this is the standard priority for recording.
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            runCatching { loop() }.onFailure { if (running) onError(it) }
        }
        log(
            "streaming ${captureSampleRate}Hz -> ${outputSampleRate}Hz, ratio $nominalRatio, " +
                "${SystemAudioCapture.CHUNK_MILLIS} ms chunks",
        )
    }

    /**
     * Adds a receiver to the fan-out, having first padded it up to the group's
     * clock so its first live packet is the group's next one.
     *
     * @return the group timestamp this sink was padded up to, i.e. where it
     *   joined. Returned rather than left to be read afterwards because reading
     *   [groupTimestamp] again races the audio thread, and the service needs the
     *   exact value to account for what this link missed.
     * @throws IllegalStateException if the session cannot be walked up to the
     *   group clock in a bounded number of passes.
     */
    fun addSink(session: RaopSession): Int {
        // The cheap version of this check belongs in the service, before it pays
        // for a handshake. This one is the backstop that cannot be bypassed: a
        // sink at another rate would interpret every timestamp we send it
        // differently, and the fault would present as one speaker slowly
        // sliding out of step rather than as anything obviously wrong.
        require(session.sampleRate == outputSampleRate) {
            "the group streams at ${outputSampleRate}Hz; this receiver wants ${session.sampleRate}Hz"
        }

        repeat(CATCH_UP_ATTEMPTS) {
            // Unlocked, and that is the point. This pad is not a few
            // milliseconds: the joiner's counter was fixed before its handshake
            // began, so the gap is the whole handshake -- 0.3-1 s routinely, up
            // to a full ten-second RTSP read timeout against a wedged receiver.
            // Padding that while holding the lock would stall every receiver
            // already playing, for seconds, to admit one more.
            //
            // A prime burst is free of real time, so each pass closes ~97% of
            // whatever gap it found; two are enough from ten seconds behind.
            session.primeTo(groupTimestamp)

            var joinedAt = 0
            var joined = false
            synchronized(sinkLock) {
                if (RtpClock.framesBetween(session.nextTimestamp, groupTimestamp) <=
                    MAX_LOCKED_CATCH_UP_FRAMES
                ) {
                    // Only what the audio thread produced while we were
                    // unlocked, so at most a handful of packets -- cheap enough
                    // to finish holding the lock, which is what makes the join
                    // atomic against the fan-out.
                    session.primeTo(groupTimestamp)
                    sinks += session
                    joinedAt = groupTimestamp
                    joined = true
                }
            }
            if (joined) {
                // Once per join. Never per packet: see AGENTS.md on logging.
                log("receiver joined the group at rtp $joinedAt")
                return joinedAt
            }
        }
        throw IllegalStateException("could not catch up to the group clock")
    }

    /**
     * Takes a receiver out of the fan-out.
     *
     * Must be called *before* the session is closed. A sink removed here can
     * still be handed at most the one packet already in flight, which is
     * harmless — `sendFrames` returns immediately once the session is no longer
     * running — whereas a closed session left in the array would take a send
     * error per packet.
     *
     * @return the group timestamp at the instant this sink was removed, so the
     *   service can difference it against a later rejoin.
     */
    fun removeSink(session: RaopSession): Int {
        val removedAt = synchronized(sinkLock) {
            sinks = sinks.filterNot { it === session }.toTypedArray()
            groupTimestamp
        }
        log("receiver left the group at rtp $removedAt")
        return removedAt
    }

    fun stop() {
        running = false
        synchronized(sinkLock) { sinks = emptyArray() }
        // stop() can be reached from the worker itself, by way of onError;
        // joining then would just block until the timeout.
        worker?.takeIf { it != Thread.currentThread() }?.join(2_000)
        worker = null
        runCatching { record.stop() }
        runCatching { record.release() }
        runCatching { resampler.close() }
    }

    private fun loop() {
        val floats = inputBuffer.asFloatBuffer()

        while (running) {
            val read = record.read(
                captureBuffer, 0, captureBuffer.size, AudioRecord.READ_BLOCKING,
            )

            // A negative result is terminal, never transient: it means the
            // record is dead or invalid, most often because a newer
            // MediaProjection revoked the one this capture belongs to. Retrying
            // would spin forever burning CPU, so stop and report once.
            if (read < 0) {
                if (running) onError(IllegalStateException(describeReadError(read)))
                return
            }
            if (read == 0) continue

            val framesRead = read / channels
            framesCaptured += framesRead
            inputFramesTotal += framesRead
            reportLevel(read)

            floats.clear()
            floats.put(captureBuffer, 0, read)

            val progress = resampler.process(
                input = inputBuffer,
                inputFrames = framesRead,
                output = outputBuffer,
                outputFrameCapacity = outputFrameCapacity,
                ratio = ratio,
            )
            outputFramesTotal += progress.outputFramesGenerated

            appendAndSend(progress.outputFramesGenerated)
            updateDrift()
        }
    }

    /**
     * Retrims the resample ratio.
     *
     * Once a second, not once a chunk: the controller's own time constants are
     * tens of seconds, and a per-chunk update would only feed it the jitter of
     * when `read` happened to return.
     */
    private fun updateDrift() {
        val now = System.nanoTime()
        if (now - lastDriftNanos < DRIFT_INTERVAL_NANOS) return
        val first = lastDriftNanos == 0L
        lastDriftNanos = now

        val before = drift.discontinuities
        ratio = drift.update(inputFramesTotal, outputFramesTotal, now)

        if (drift.discontinuities > before) {
            // A jump this size is a real gap in the audio, not clock drift.
            // Logged individually because each one is a dropout the user may
            // have heard, and the point of the log is to be able to say when.
            log(
                "DROPOUT: capture discontinuity, error jumped past " +
                    "${DriftController.DEFAULT_DISCONTINUITY_MILLIS} ms " +
                    "(discontinuity #${drift.discontinuities}, ${framesCaptured} frames in)",
            )
            return
        }

        // Otherwise once a minute: enough to see the lock settle over a soak,
        // rare enough not to bury the log.
        if (first || now - lastDriftLogNanos >= DRIFT_LOG_INTERVAL_NANOS) {
            lastDriftLogNanos = now
            log(
                "drift %+.1f ppm, error %+.1f ms, correction %+.1f ms total".format(
                    drift.correctionPpm, drift.errorMillis, drift.accumulatedCorrectionMillis,
                ),
            )
        }
    }

    private var lastDriftNanos = 0L
    private var lastDriftLogNanos = 0L

    /**
     * Converts resampled floats to 16-bit and emits whole packets.
     *
     * There is no "nobody is listening" short cut here any more: the packet is
     * assembled either way, and [emitPacket] decides whether it goes out or is
     * counted as lost. In particular [pendingCount] is never reset from
     * outside, because the packetisation buffer is now shared across every sink
     * — dropping a partial packet on a join would truncate that packet for
     * every receiver already playing.
     */
    private fun appendAndSend(frames: Int) {
        if (frames <= 0) return
        val out = outputBuffer.asFloatBuffer()

        for (i in 0 until frames * channels) {
            pending[pendingCount++] = toPcm16(out.get(i))

            if (pendingCount == packetSamples) {
                emitPacket()
                pendingCount = 0
            }
        }
    }

    /**
     * Sends one assembled packet to every attached receiver, and advances the
     * group clock whether or not there is one.
     *
     * **The counter advances per packet assembled, not per packet sent.** If it
     * froze while nothing was attached, every reconnect would permanently add
     * its own outage to the stream's latency: the SYNC anchor would then tell
     * every receiver to play that much further behind real time, and per-link
     * dropped-frame accounting — which is nothing but a difference of this
     * counter across an absence — would read zero.
     *
     * The fan-out itself runs unlocked and is still exactly race-free, and the
     * reason is the ordering. [addSink] pads a joiner to the *current*
     * [groupTimestamp], which this method has already advanced before releasing
     * the lock, so a sink appended part-way through the loop below was padded to
     * `ts + 352` and receives the *next* packet: never this one, never twice,
     * never a gap.
     *
     * Taking a monitor on the audio thread is established practice here rather
     * than a new risk: `PacketRing.store` is `synchronized` and is already
     * called from this same thread on every single packet, with a KDoc arguing
     * this exact case. Shipped and measured.
     */
    private fun emitPacket() {
        var ts = 0
        val current = synchronized(sinkLock) {
            ts = groupTimestamp
            groupTimestamp = ts + RaopPackets.FRAMES_PER_PACKET
            sinks
        }

        if (current.isEmpty()) {
            framesDropped += RaopPackets.FRAMES_PER_PACKET
            return
        }
        // Indexed on purpose; see the comment on `sinks`.
        for (i in current.indices) {
            current[i].sendFrames(pending, RaopPackets.FRAMES_PER_PACKET, ts)
        }
    }

    /**
     * Float to 16-bit with clamping. The mix is float and can exceed full
     * scale, so wrapping instead of clamping would turn a loud passage into
     * loud clicks.
     */
    private fun toPcm16(sample: Float): Short {
        val scaled = (sample * 32767f).roundToInt()
        return scaled.coerceIn(-32768, 32767).toShort()
    }

    /**
     * Periodic peak level of the captured mix.
     *
     * Silence here and silence at the receiver are completely different faults:
     * a flat zero means nothing was captured at all -- no audio playing, or the
     * source app opted out of playback capture -- whereas a healthy level with
     * a silent speaker points at the protocol or timing instead.
     */
    private fun reportLevel(samples: Int) {
        var peak = 0f
        for (i in 0 until samples) {
            val magnitude = kotlin.math.abs(captureBuffer[i])
            if (magnitude > peak) peak = magnitude
        }
        if (peak > windowPeak) windowPeak = peak
        lastPeak = windowPeak

        val now = System.nanoTime()
        if (now - lastLevelReportNanos < LEVEL_REPORT_INTERVAL_NANOS) return
        lastLevelReportNanos = now

        log(
            "capture peak %.4f (%s), %d frames captured".format(
                windowPeak,
                if (windowPeak < 1e-6f) "SILENT" else "audio present",
                framesCaptured,
            ),
        )
        windowPeak = 0f
    }

    private var windowPeak = 0f
    private var lastLevelReportNanos = 0L

    /**
     * Peak of the current reporting window, for the stats view.
     *
     * Read from the UI thread while the audio thread writes it, hence volatile;
     * a reading that is one window stale is harmless for a level meter.
     */
    @Volatile
    var lastPeak: Float = 0f
        private set

    private fun describeReadError(code: Int): String = when (code) {
        AudioRecord.ERROR_INVALID_OPERATION -> "Capture was not started"
        AudioRecord.ERROR_BAD_VALUE -> "Capture became invalid (screen capture permission was replaced or revoked)"
        AudioRecord.ERROR_DEAD_OBJECT -> "Capture died"
        else -> "AudioRecord read failed: $code"
    }

    private companion object {
        const val LEVEL_REPORT_INTERVAL_NANOS = 2_000_000_000L
        const val DRIFT_INTERVAL_NANOS = 1_000_000_000L
        const val DRIFT_LOG_INTERVAL_NANOS = 60_000_000_000L

        /**
         * How far behind a joiner may still be when [addSink] takes the lock and
         * finishes the job there.
         *
         * Four packets is ~32 ms of stream and roughly half a millisecond of
         * work to encode and send, against the 64 ms of slack every capture
         * chunk leaves ([SystemAudioCapture.CHUNK_MILLIS]) — small enough that
         * the audio thread cannot notice it waiting.
         */
        const val MAX_LOCKED_CATCH_UP_FRAMES = 4 * RaopPackets.FRAMES_PER_PACKET

        /**
         * Passes at closing the gap before the join is given up on.
         *
         * Each pass closes ~97% of whatever gap it found, so eight is far more
         * than any healthy link needs. The number exists for the unhealthy one:
         * it turns a receiver that cannot keep up into a single failed join
         * rather than a thread spinning against it forever.
         */
        const val CATCH_UP_ATTEMPTS = 8
    }

    private fun directFloats(count: Int): ByteBuffer =
        ByteBuffer.allocateDirect(count * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
}
