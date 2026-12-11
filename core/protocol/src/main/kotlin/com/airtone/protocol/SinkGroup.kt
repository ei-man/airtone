package com.airtone.protocol

import com.airtone.model.AudioSink

/**
 * The group clock and the fan-out: every receiver gets the same packet at the
 * same timestamp, which is what keeps them in step.
 *
 * The clock exists before any receiver and runs whether or not one is
 * attached, so every receiver joins the same way, the first included. It
 * advances per packet assembled, not sent: frozen during an outage, every
 * reconnect would add its gap to the latency for good.
 *
 * [emit] is called by the audio thread; [join] and [leave] by anyone.
 */
class SinkGroup(
    val sampleRate: Int,
    /** Frames every member holds, in whole packets; differing depths would echo. */
    val latencyFrames: Int,
    startTimestamp: Int,
    private val log: (String) -> Unit = {},
) {
    init {
        require(latencyFrames % AudioSink.FRAMES_PER_PACKET == 0) {
            "group depth $latencyFrames is not a whole number of packets"
        }
    }

    /**
     * Where packets go. An array walked by index, since iterating a `List`
     * allocates per packet. Replaced, never mutated, and only under [lock].
     */
    private var sinks: Array<AudioSink> = emptyArray()

    /** Guards [sinks] and [timestamp] together. */
    private val lock = Any()

    /** The RTP time of the group's next packet; read unlocked by a joiner. */
    @Volatile var timestamp: Int = startTimestamp
        private set

    /** Frames produced while no receiver was attached; never replayed. */
    @Volatile var framesUnheard: Long = 0L
        private set

    /**
     * Pads [sink] up to the group clock and adds it, so its first live packet
     * is the group's next one.
     *
     * @return the group timestamp it joined at.
     * @throws IllegalStateException if it can't be walked up to the clock in a
     *   bounded number of passes.
     */
    fun join(sink: AudioSink): Int {
        require(sink.sampleRate == sampleRate) {
            "the group streams at ${sampleRate}Hz; this receiver wants ${sink.sampleRate}Hz"
        }
        repeat(CATCH_UP_ATTEMPTS) {
            // Unlocked: the gap is the whole handshake, up to seconds, and
            // holding the lock would stall every playing receiver. Each pass
            // closes ~97% of the gap.
            sink.primeTo(timestamp)
            synchronized(lock) {
                if (RtpClock.framesBetween(sink.nextTimestamp, timestamp) in 0..MAX_LOCKED_CATCH_UP_FRAMES) {
                    // A few packets at most; finishing under the lock makes
                    // the join atomic against the fan-out.
                    sink.primeTo(timestamp)
                    check(sink.nextTimestamp == timestamp) {
                        "sink did not reach group timestamp $timestamp (at ${sink.nextTimestamp})"
                    }
                    sinks += sink
                    log("receiver joined the group at rtp $timestamp")
                    return timestamp
                }
            }
        }
        throw IllegalStateException("could not catch up to the group clock")
    }

    /**
     * Takes [sink] out of the fan-out; a no-op if it isn't in it. Call it
     * before closing the sink, which would otherwise take a send error per packet.
     *
     * @return the group timestamp when it left.
     */
    fun leave(sink: AudioSink): Int = synchronized(lock) {
        sinks = sinks.filterNot { it === sink }.toTypedArray()
        timestamp
    }

    fun leaveAll() = synchronized(lock) { sinks = emptyArray() }

    /**
     * Sends one packet of [frames] to every member. The clock advances first,
     * so a sink joined mid-loop was padded to the next packet, never this one;
     * the fan-out then runs unlocked.
     */
    fun emit(pcm: ShortArray) {
        var ts = 0
        val current = synchronized(lock) {
            ts = timestamp
            timestamp = ts + AudioSink.FRAMES_PER_PACKET
            sinks
        }
        if (current.isEmpty()) {
            framesUnheard += AudioSink.FRAMES_PER_PACKET
            return
        }
        for (i in current.indices) {
            current[i].sendFrames(pcm, AudioSink.FRAMES_PER_PACKET, ts)
        }
    }

    private companion object {
        /**
         * How far behind a joiner may be to finish under the lock: about half a
         * millisecond of work, well inside a capture chunk.
         */
        const val MAX_LOCKED_CATCH_UP_FRAMES = 4 * AudioSink.FRAMES_PER_PACKET

        /** Far more than a healthy link needs; a receiver that can't keep up fails once. */
        const val CATCH_UP_ATTEMPTS = 8
    }
}
