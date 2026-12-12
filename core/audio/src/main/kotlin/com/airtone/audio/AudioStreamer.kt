package com.airtone.audio

import android.media.AudioRecord
import android.os.Process
import com.airtone.dsp.Resampler
import com.airtone.model.AudioSink
import com.airtone.model.DriftController
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.sin

/**
 * Moves captured audio to the receiver: read, resample, convert, packetise.
 *
 * One thread does all of it: `AudioRecord.read` blocks until a chunk is ready,
 * which paces the pipeline at real time. Nothing allocates in steady state.
 *
 * Packets go to [group]; receivers join and leave it under a capture that
 * never stops, since restarting capture would need fresh consent from an
 * activity.
 */
class AudioStreamer(
    /** Read only by the worker once started; [replaceRecord] swaps it. */
    private var record: AudioRecord,
    val group: SinkGroup,
    val captureSampleRate: Int,
    private val onError: (Throwable) -> Unit = {},
    private val log: (String) -> Unit = {},
) {

    private val channels = SystemAudioCapture.CHANNELS
    private val framesPerChunk = SystemAudioCapture.framesPerChunk(captureSampleRate)
    private val outputSampleRate = group.sampleRate
    private val nominalRatio = outputSampleRate.toDouble() / captureSampleRate.toDouble()

    /**
     * MEDIUM: ~120 dB SNR for a third of BEST's CPU. The output is 16-bit
     * (~98 dB), so BEST's extra is below what the wire carries, and resampling
     * is the app's largest CPU cost. FASTEST (~97 dB) would be audible.
     */
    private val resampler = Resampler(channels = channels)

    /** Holds the output rate at [outputSampleRate] against the clock SYNC uses. */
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

    private val packets = PacketAccumulator(channels, group)

    @Volatile private var running = false
    private var worker: Thread? = null

    /** A capture waiting to take over at the next chunk ([replaceRecord]). */
    private val nextRecord = AtomicReference<AudioRecord?>(null)

    @Volatile var framesCaptured: Long = 0L
        private set

    @Volatile private var lastAudibleFrame = 0L
    val prolongedSilence: Boolean
        get() = framesCaptured - lastAudibleFrame >= 8L * captureSampleRate

    // Create the pulse off the audio thread. Closing an older sheet must not stop a newer preview.
    private val calibration = AtomicReference<FloatArray?>(null)

    fun playClicks(): AutoCloseable {
        val pulse = FloatArray(captureSampleRate / 100) { i ->
            val t = i.toDouble() / captureSampleRate
            (0.06 * (1 - 100 * t) * sin(2 * PI * 1000 * t)).toFloat()
        }
        calibration.set(pulse)
        return AutoCloseable { calibration.compareAndSet(pulse, null) }
    }

    private fun replaceWithClicks(pulse: FloatArray, frames: Int) {
        captureBuffer.fill(0f, 0, frames * channels)
        val interval = captureSampleRate / 2
        var position = (framesCaptured % interval).toInt()
        for (frame in 0 until frames) {
            if (position < pulse.size) {
                for (channel in 0 until channels) captureBuffer[frame * channels + channel] = pulse[position]
            }
            if (++position == interval) position = 0
        }
    }

    private var outputFramesTotal = 0L

    fun start() {
        check(!running) { "already started" }
        record.startRecording()
        check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
            "AudioRecord failed to start recording"
        }
        running = true
        worker = thread(name = "airtone-audio") {
            // Or a busy UI causes dropouts.
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                runCatching { loop() }.onFailure { if (running) onError(it) }
            } finally {
                // Free record + native resampler after loop exits so stop() cannot src_delete mid-process.
                nextRecord.getAndSet(null)?.let(::release)
                release(record)
                runCatching { resampler.close() }
            }
        }
        log(
            "streaming ${captureSampleRate}Hz -> ${outputSampleRate}Hz, ratio $nominalRatio, " +
                "${SystemAudioCapture.CHUNK_MILLIS} ms chunks",
        )
    }

    /**
     * Moves capture onto [replacement], which must already be recording at
     * [captureSampleRate], so the receivers hear the new source without a
     * reconnect. The worker swaps at its next chunk and releases the old one.
     */
    fun replaceRecord(replacement: AudioRecord) {
        nextRecord.getAndSet(replacement)?.let(::release)
        // Lost the race with stop(): nobody will take it over.
        if (!running) nextRecord.getAndSet(null)?.let(::release)
    }

    private fun swapRecordIfAsked() {
        val replacement = nextRecord.getAndSet(null) ?: return
        release(record)
        record = replacement
        // It has buffered since it started; that audio is older than what the
        // old capture just delivered, so play on from now.
        var drained = 0
        while (true) {
            val read = record.read(captureBuffer, 0, captureBuffer.size, AudioRecord.READ_NON_BLOCKING)
            if (read <= 0) break
            drained += read / channels
        }
        log("capture source changed, skipped $drained buffered frames")
    }

    fun stop() {
        val wasRunning = running
        running = false
        group.leaveAll()
        // Stop record before joining: READ_BLOCKING stalls while a single-app capture is quiet.
        runCatching { record.stop() }
        val thread = worker
        worker = null
        if (thread != null) {
            // Can be the worker itself, by way of onError.
            if (thread != Thread.currentThread()) thread.join(2_000)
        } else if (!wasRunning) {
            nextRecord.getAndSet(null)?.let(::release)
            release(record)
            runCatching { resampler.close() }
        }
    }

    private fun loop() {
        val inFloats = inputBuffer.asFloatBuffer()
        val outFloats = outputBuffer.asFloatBuffer()

        while (running) {
            swapRecordIfAsked()
            val read = record.read(
                captureBuffer, 0, captureBuffer.size, AudioRecord.READ_BLOCKING,
            )
            if (!running) return

            // Negative is terminal (usually a newer MediaProjection revoked
            // ours): retrying would spin forever.
            if (read < 0) {
                onError(IllegalStateException(describeReadError(read)))
                return
            }
            if (read == 0) continue

            val framesRead = read / channels
            calibration.get()?.let { replaceWithClicks(it, framesRead) }
            framesCaptured += framesRead
            scrubAndReportLevel(read)

            outputFramesTotal += processResampledChunk(
                captureBuffer = captureBuffer,
                framesRead = framesRead,
                channels = channels,
                inFloats = inFloats,
                outFloats = outFloats,
                outputFrameCapacity = outputFrameCapacity,
                resample = { remaining, capacity ->
                    resampler.process(
                        input = inputBuffer,
                        inputFrames = remaining,
                        output = outputBuffer,
                        outputFrameCapacity = capacity,
                        ratio = ratio,
                    )
                },
                onOutput = { out, generated -> packets.append(out, generated) },
            )
            updateDrift()
        }
    }

    /**
     * Retrims the resample ratio once a second: the controller's time constants
     * are tens of seconds, and per chunk it would only see `read` jitter.
     */
    private fun updateDrift() {
        val now = System.nanoTime()
        if (now - lastDriftNanos < DRIFT_INTERVAL_NANOS) return
        val first = lastDriftNanos == 0L
        lastDriftNanos = now

        val before = drift.discontinuities
        ratio = drift.update(framesCaptured, outputFramesTotal, now)

        if (drift.discontinuities > before) {
            // A real gap, not drift: each one is a dropout the user may have heard.
            log(
                "DROPOUT: capture discontinuity, error jumped past " +
                    "${DriftController.DEFAULT_DISCONTINUITY_MILLIS} ms " +
                    "(discontinuity #${drift.discontinuities}, ${framesCaptured} frames in)",
            )
            return
        }

        // Otherwise once a minute.
        if (first || now - lastDriftLogNanos >= DRIFT_LOG_INTERVAL_NANOS) {
            lastDriftLogNanos = now
            log(
                "drift %+.1f ppm, error %+.1f ms, correction %+.1f ms total".format(
                    Locale.US,
                    drift.correctionPpm, drift.errorMillis, drift.accumulatedCorrectionMillis,
                ),
            )
        }
    }

    private var lastDriftNanos = 0L
    private var lastDriftLogNanos = 0L
    private var lastReportedPresent: Boolean? = null

    /** Peak of the current reporting window, for the stats view. */
    @Volatile
    var lastPeak: Float = 0f
        private set

    /**
     * Zeroes non-finite samples so one bad float from an app cannot poison the
     * resampler filter or crash conversion, and logs transitions between silence
     * and audio (avoiding periodic disk log writes from the audio thread).
     */
    private fun scrubAndReportLevel(samples: Int) {
        var peak = 0f
        for (i in 0 until samples) {
            val s = captureBuffer[i]
            if (!s.isFinite()) {
                captureBuffer[i] = 0f
                continue
            }
            val magnitude = kotlin.math.abs(s)
            if (magnitude > peak) peak = magnitude
        }
        if (peak >= 1e-6f) lastAudibleFrame = framesCaptured
        if (peak > windowPeak) windowPeak = peak
        lastPeak = windowPeak

        val now = System.nanoTime()
        if (now - lastLevelReportNanos < LEVEL_REPORT_INTERVAL_NANOS) return
        lastLevelReportNanos = now

        val present = windowPeak >= 1e-6f
        if (present != lastReportedPresent) {
            lastReportedPresent = present
            log(
                "capture peak %.4f (%s), %d frames captured".format(
                    Locale.US,
                    windowPeak,
                    if (present) "audio present" else "SILENT",
                    framesCaptured,
                ),
            )
        }
        windowPeak = 0f
    }

    private var windowPeak = 0f
    private var lastLevelReportNanos = 0L

    private fun release(capture: AudioRecord) {
        runCatching { capture.stop() }
        runCatching { capture.release() }
    }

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

/**
 * Resamples all [framesRead] frames from [captureBuffer] across multiple passes
 * if output capacity limits one pass, ensuring nothing is truncated or dropped.
 */
internal inline fun processResampledChunk(
    captureBuffer: FloatArray,
    framesRead: Int,
    channels: Int,
    inFloats: FloatBuffer,
    outFloats: FloatBuffer,
    outputFrameCapacity: Int,
    resample: (inputFrames: Int, outputFrameCapacity: Int) -> Resampler.Progress,
    onOutput: (out: FloatBuffer, generatedFrames: Int) -> Unit,
): Long {
    var consumed = 0
    var generated = 0L
    while (consumed < framesRead) {
        val remaining = framesRead - consumed
        inFloats.clear()
        inFloats.put(captureBuffer, consumed * channels, remaining * channels)
        val progress = resample(remaining, outputFrameCapacity)
        check(progress.inputFramesUsed > 0 || progress.outputFramesGenerated > 0) {
            "resampler stalled with $remaining input frames left"
        }
        consumed += progress.inputFramesUsed
        generated += progress.outputFramesGenerated
        if (progress.outputFramesGenerated > 0) {
            onOutput(outFloats, progress.outputFramesGenerated)
        }
    }
    return generated
}

/**
 * Converts resampled floats to 16-bit PCM and emits whole packets, listener or
 * not. [pendingCount] is never reset from outside: the buffer is shared, so
 * dropping a partial packet would truncate it for every receiver.
 */
internal class PacketAccumulator(
    private val channels: Int,
    private val group: SinkGroup,
) {
    private val packetSamples = AudioSink.FRAMES_PER_PACKET * channels
    private val pending = ShortArray(packetSamples)
    private var pendingCount = 0

    fun append(out: FloatBuffer, frames: Int) {
        if (frames <= 0) return
        for (i in 0 until frames * channels) {
            pending[pendingCount++] = toPcm16(out.get(i))

            if (pendingCount == packetSamples) {
                group.emit(pending)
                pendingCount = 0
            }
        }
    }

    /** Clamped: the float mix can exceed full scale, and wrapping would click. */
    private fun toPcm16(sample: Float): Short {
        if (!sample.isFinite()) return 0
        // Math.round clamps extreme/non-finite floats cleanly unlike Float.roundToInt(), which throws.
        return java.lang.Math.round(sample * 32767f).coerceIn(-32768, 32767).toShort()
    }
}
