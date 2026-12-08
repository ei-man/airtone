package com.airtone.audio

import android.media.AudioRecord
import android.os.Process
import com.airtone.dsp.Resampler
import com.airtone.model.AudioSink
import com.airtone.model.DriftController
import com.airtone.protocol.RtpClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * Moves captured audio to the receiver: read, resample, convert, packetise.
 *
 * One thread does all of it: `AudioRecord.read` blocks until a chunk is ready,
 * which paces the pipeline at real time. Nothing allocates in steady state.
 *
 * Sessions are attached, not owned: restarting capture would need fresh
 * consent from an activity, so receivers are swapped under a capture that
 * never stops. It also owns the group clock ([groupTimestamp]).
 */
class AudioStreamer(
    /** Read only by the worker once started; [replaceRecord] swaps it. */
    private var record: AudioRecord,
    /** Already `open()`ed; its timestamp and depth become the group's. */
    firstSink: AudioSink,
    val captureSampleRate: Int,
    val outputSampleRate: Int,
    private val onError: (Throwable) -> Unit = {},
    private val log: (String) -> Unit = {},
) {

    private val channels = SystemAudioCapture.CHANNELS
    private val framesPerChunk = SystemAudioCapture.framesPerChunk(captureSampleRate)
    private val nominalRatio = outputSampleRate.toDouble() / captureSampleRate.toDouble()

    /**
     * MEDIUM: ~120 dB SNR for a third of BEST's CPU. The output is 16-bit
     * (~98 dB), so BEST's extra is below what the wire carries, and resampling
     * is the app's largest CPU cost. FASTEST (~97 dB) would be audible.
     */
    private val resampler = Resampler(channels = channels, quality = Resampler.Quality.MEDIUM)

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

    private val packetSamples = AudioSink.FRAMES_PER_PACKET * channels
    private val pending = ShortArray(packetSamples * 8)
    private var pendingCount = 0

    @Volatile private var running = false
    private var worker: Thread? = null

    /** A capture waiting to take over at the next chunk ([replaceRecord]). */
    private val nextRecord = AtomicReference<AudioRecord?>(null)

    /**
     * Where packets go. An array walked by index, since iterating a `List`
     * allocates per packet. Replaced, never mutated, and only under [sinkLock].
     */
    private var sinks: Array<AudioSink> = arrayOf(firstSink)

    /** Guards [sinks] and [groupTimestamp] together. */
    private val sinkLock = Any()

    /**
     * The RTP time of the group's next packet. Every receiver gets the same
     * packet and timestamp, which is what keeps them in step. Adopted from the
     * first sink; read unlocked by a joiner ([addSink]).
     */
    @Volatile var groupTimestamp: Int = firstSink.nextTimestamp
        private set

    /** The depth every member holds, in whole packets; differing depths would echo. */
    val groupLatencyFrames: Int = firstSink.targetLatencyFrames

    @Volatile var framesCaptured: Long = 0L
        private set

    /**
     * Frames produced while **no receiver** was attached. Per-receiver losses
     * are the service's, from [groupTimestamp]. Not replayed later: that would
     * leave the speaker permanently behind the phone.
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
            // Or a busy UI causes dropouts.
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
     * @return the group timestamp it joined at; reading [groupTimestamp]
     *   afterwards would race the audio thread.
     * @throws IllegalStateException if the session cannot be walked up to the
     *   group clock in a bounded number of passes.
     */
    fun addSink(session: AudioSink): Int {
        // The backstop: at another rate one speaker would slowly slide out of step.
        require(session.sampleRate == outputSampleRate) {
            "the group streams at ${outputSampleRate}Hz; this receiver wants ${session.sampleRate}Hz"
        }

        repeat(CATCH_UP_ATTEMPTS) {
            // Unlocked: the gap is the whole handshake, up to seconds, and
            // holding the lock would stall every playing receiver. Each pass
            // closes ~97% of the gap.
            session.primeTo(groupTimestamp)

            var joinedAt = 0
            var joined = false
            synchronized(sinkLock) {
                if (RtpClock.framesBetween(session.nextTimestamp, groupTimestamp) <=
                    MAX_LOCKED_CATCH_UP_FRAMES
                ) {
                    // A few packets at most; finishing under the lock makes the
                    // join atomic against the fan-out.
                    session.primeTo(groupTimestamp)
                    sinks += session
                    joinedAt = groupTimestamp
                    joined = true
                }
            }
            if (joined) {
                log("receiver joined the group at rtp $joinedAt")
                return joinedAt
            }
        }
        throw IllegalStateException("could not catch up to the group clock")
    }

    /**
     * Takes a receiver out of the fan-out. Call it *before* closing the session,
     * which would otherwise take a send error per packet.
     *
     * @return the group timestamp when it left, to difference against a rejoin.
     */
    fun removeSink(session: AudioSink): Int {
        val removedAt = synchronized(sinkLock) {
            sinks = sinks.filterNot { it === session }.toTypedArray()
            groupTimestamp
        }
        log("receiver left the group at rtp $removedAt")
        return removedAt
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
        running = false
        nextRecord.getAndSet(null)?.let(::release)
        synchronized(sinkLock) { sinks = emptyArray() }
        // Can be the worker itself, by way of onError.
        worker?.takeIf { it != Thread.currentThread() }?.join(2_000)
        worker = null
        release(record)
        runCatching { resampler.close() }
    }

    private fun loop() {
        val floats = inputBuffer.asFloatBuffer()

        while (running) {
            swapRecordIfAsked()
            val read = record.read(
                captureBuffer, 0, captureBuffer.size, AudioRecord.READ_BLOCKING,
            )

            // Negative is terminal (usually a newer MediaProjection revoked
            // ours): retrying would spin forever.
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
     * Retrims the resample ratio once a second: the controller's time constants
     * are tens of seconds, and per chunk it would only see `read` jitter.
     */
    private fun updateDrift() {
        val now = System.nanoTime()
        if (now - lastDriftNanos < DRIFT_INTERVAL_NANOS) return
        val first = lastDriftNanos == 0L
        lastDriftNanos = now

        val before = drift.discontinuities
        ratio = drift.update(inputFramesTotal, outputFramesTotal, now)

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
                    drift.correctionPpm, drift.errorMillis, drift.accumulatedCorrectionMillis,
                ),
            )
        }
    }

    private var lastDriftNanos = 0L
    private var lastDriftLogNanos = 0L

    /**
     * Converts resampled floats to 16-bit and emits whole packets, listener or
     * not. [pendingCount] is never reset from outside: the buffer is shared, so
     * dropping a partial packet would truncate it for every receiver.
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
     * Sends one packet to every attached receiver.
     *
     * **The clock advances per packet assembled, not sent.** Frozen during an
     * outage, every reconnect would add its gap to the latency for good.
     *
     * The fan-out runs unlocked yet race-free: the clock is advanced first, so a
     * sink appended mid-loop was padded to the next packet, never this one.
     * The lock is all but uncontended.
     */
    private fun emitPacket() {
        var ts = 0
        val current = synchronized(sinkLock) {
            ts = groupTimestamp
            groupTimestamp = ts + AudioSink.FRAMES_PER_PACKET
            sinks
        }

        if (current.isEmpty()) {
            framesDropped += AudioSink.FRAMES_PER_PACKET
            return
        }
        for (i in current.indices) {
            current[i].sendFrames(pending, AudioSink.FRAMES_PER_PACKET, ts)
        }
    }

    /** Clamped: the float mix can exceed full scale, and wrapping would click. */
    private fun toPcm16(sample: Float): Short {
        val scaled = (sample * 32767f).roundToInt()
        return scaled.coerceIn(-32768, 32767).toShort()
    }

    /**
     * Periodic peak of the captured mix. Zero means nothing was captured (or the
     * app opts out of capture); a level with a silent speaker points at the
     * protocol instead.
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

    /** Peak of the current reporting window, for the stats view. */
    @Volatile
    var lastPeak: Float = 0f
        private set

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

        /**
         * How far behind a joiner may be for [addSink] to finish under the lock:
         * about half a millisecond of work, well inside a capture chunk.
         */
        const val MAX_LOCKED_CATCH_UP_FRAMES = 4 * AudioSink.FRAMES_PER_PACKET

        /** Far more than a healthy link needs; a receiver that can't keep up fails once. */
        const val CATCH_UP_ATTEMPTS = 8
    }

    private fun directFloats(count: Int): ByteBuffer =
        ByteBuffer.allocateDirect(count * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
}
