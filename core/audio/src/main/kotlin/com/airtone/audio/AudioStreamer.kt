package com.airtone.audio

import android.media.AudioRecord
import android.os.Process
import com.airtone.dsp.Resampler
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
 */
class AudioStreamer(
    private val record: AudioRecord,
    private val session: RaopSession,
    private val captureSampleRate: Int,
    private val outputSampleRate: Int,
    private val onError: (Throwable) -> Unit = {},
    private val log: (String) -> Unit = {},
) {

    private val channels = SystemAudioCapture.CHANNELS
    private val framesPerChunk = SystemAudioCapture.framesPerChunk(captureSampleRate)
    private val ratio = outputSampleRate.toDouble() / captureSampleRate.toDouble()

    private val resampler = Resampler(channels = channels, quality = Resampler.Quality.BEST)

    private val captureBuffer = FloatArray(framesPerChunk * channels)
    private val inputBuffer: ByteBuffer = directFloats(framesPerChunk * channels)

    // Output can exceed input*ratio slightly as the sinc filter drains.
    private val outputFrameCapacity = (framesPerChunk * ratio).toInt() + 64
    private val outputBuffer: ByteBuffer = directFloats(outputFrameCapacity * channels)

    private val packetSamples = RaopPackets.FRAMES_PER_PACKET * channels
    private val pending = ShortArray(packetSamples * 8)
    private var pendingCount = 0

    @Volatile private var running = false
    private var worker: Thread? = null

    /** Frames captured, for diagnostics. */
    @Volatile var framesCaptured: Long = 0L
        private set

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
        log("streaming ${captureSampleRate}Hz -> ${outputSampleRate}Hz, ratio $ratio")
    }

    fun stop() {
        running = false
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

            appendAndSend(progress.outputFramesGenerated)
        }
    }

    /** Converts resampled floats to 16-bit and emits whole packets. */
    private fun appendAndSend(frames: Int) {
        if (frames <= 0) return
        val out = outputBuffer.asFloatBuffer()

        for (i in 0 until frames * channels) {
            pending[pendingCount++] = toPcm16(out.get(i))

            if (pendingCount == packetSamples) {
                session.sendFrames(pending, RaopPackets.FRAMES_PER_PACKET)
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
    }

    private fun directFloats(count: Int): ByteBuffer =
        ByteBuffer.allocateDirect(count * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
}
