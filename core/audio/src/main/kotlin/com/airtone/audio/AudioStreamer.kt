package com.airtone.audio

import android.media.AudioRecord
import android.os.Process
import com.airtone.dsp.Resampler
import com.airtone.model.DriftController
import com.airtone.protocol.RaopPackets
import com.airtone.protocol.RaopSession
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
 * The session is *attached*, not owned. Capture has to survive a receiver going
 * away — a reconnect that stopped and restarted `AudioRecord` would need fresh
 * capture consent, which cannot be obtained without an activity, so the session
 * is swapped underneath a capture that never stops. While nothing is attached
 * the audio is resampled and thrown away; see [framesDropped].
 */
class AudioStreamer(
    private val record: AudioRecord,
    session: RaopSession?,
    private val captureSampleRate: Int,
    private val outputSampleRate: Int,
    private val onError: (Throwable) -> Unit = {},
    private val log: (String) -> Unit = {},
) {

    private val channels = SystemAudioCapture.CHANNELS
    private val framesPerChunk = SystemAudioCapture.framesPerChunk(captureSampleRate)
    private val nominalRatio = outputSampleRate.toDouble() / captureSampleRate.toDouble()

    private val resampler = Resampler(channels = channels, quality = Resampler.Quality.BEST)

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
     * Where packets go. Replaced by a reconnect, and null in between.
     *
     * Read on the audio thread on every packet and written from the service, so
     * it is volatile; the worst a stale read can do is send one packet to a
     * session that is already closed, which that session ignores.
     */
    @Volatile
    private var sink: RaopSession? = session

    /** Frames captured, for diagnostics. */
    @Volatile var framesCaptured: Long = 0L
        private set

    /**
     * Frames resampled while no session was attached — audio the listener will
     * never hear. The honest measure of what a reconnect actually cost.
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
     * Points capture at a new session after a reconnect, without interrupting
     * it. The RTP stream is re-anchored by the new session, so the drift
     * controller drops its position reference — but keeps what it has learned
     * about the two clocks, which the reconnect did not change.
     */
    fun attach(session: RaopSession) {
        sink = session
        drift.reanchor()
        pendingCount = 0
        log("capture attached to a new session")
    }

    /** Stops sending while keeping capture alive. Frames are counted and dropped. */
    fun detach() {
        sink = null
    }

    fun stop() {
        running = false
        sink = null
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

    /** Converts resampled floats to 16-bit and emits whole packets. */
    private fun appendAndSend(frames: Int) {
        if (frames <= 0) return
        val target = sink
        if (target == null) {
            framesDropped += frames
            pendingCount = 0
            return
        }
        val out = outputBuffer.asFloatBuffer()

        for (i in 0 until frames * channels) {
            pending[pendingCount++] = toPcm16(out.get(i))

            if (pendingCount == packetSamples) {
                target.sendFrames(pending, RaopPackets.FRAMES_PER_PACKET)
                pendingCount = 0
            }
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
    }

    private fun directFloats(count: Int): ByteBuffer =
        ByteBuffer.allocateDirect(count * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
}
