package com.airtone.model

/**
 * How far ahead of the receiver's playback point the stream is kept.
 *
 * Deeper means a lost packet has more time to be retransmitted before the gap
 * reaches the speaker, and it is also what sizes the retransmit ring; shallower
 * means stopping, switching and volume changes take effect sooner.
 *
 * ### Why this is a setting and not a calculation
 *
 * The depth is ours to choose. A SYNC packet tells the receiver which frame to
 * play at which instant, so whatever gap we put between that frame and the
 * newest one we have sent *is* the buffer depth. The receiver has no say in it
 * beyond the capacity of its own buffer — which it never states.
 *
 * `Audio-Latency` at RECORD looks like it states exactly that, and does not.
 * **Neither target receiver sends the header at all**, measured: the Sonos One
 * and the Denon AVR-X3800H both answer RECORD with nothing but `Server` and
 * `CSeq`. So [AUTOMATIC] almost always falls back to [DEFAULT_MILLIS], and any
 * clamp against the "advertised" figure would have been a clamp against our own
 * guess.
 *
 * [DEFAULT_MILLIS] is two seconds, not the 250 ms an AirPort Express used to
 * report, because both target receivers were measured accepting two seconds:
 * each reports `PLAYING` over UPnP with its position advancing in real time
 * while being sent audio timestamped two seconds ahead. A quarter of a second
 * leaves almost no room for a retransmission to arrive, which would defeat the
 * point of having one.
 *
 * An explicit depth is honoured as asked. The risk it carries is real and
 * one-directional: audio timestamped further ahead than a receiver can hold may
 * be discarded, and a receiver that discards it goes silent without complaining.
 * That is why the deeper options are presented as something to try rather than
 * something to assume.
 */
enum class BufferDepth(
    /** Null means "whatever the receiver asked for, or [DEFAULT_MILLIS] if it did not". */
    val millis: Int?,
    val label: String,
) {
    AUTOMATIC(null, "Automatic"),
    MILLIS_500(500, "500 ms"),
    SECONDS_1(1_000, "1 second"),
    SECONDS_2(2_000, "2 seconds"),
    SECONDS_4(4_000, "4 seconds"),
    ;

    /**
     * Frames to stay ahead by.
     *
     * [advertisedLatencyFrames] is null when the receiver did not say, which is
     * the usual case, and is consulted only by [AUTOMATIC].
     *
     * Floored at [MINIMUM_FRAMES]: below a few packets there is not enough
     * buffer left for a retransmission to arrive in time, which defeats the
     * point of having one.
     */
    fun framesFor(sampleRate: Int, advertisedLatencyFrames: Int?): Int {
        val chosenMillis = millis
        val requested = when {
            chosenMillis != null -> (chosenMillis.toLong() * sampleRate / 1000).toInt()
            advertisedLatencyFrames != null -> advertisedLatencyFrames
            else -> (DEFAULT_MILLIS.toLong() * sampleRate / 1000).toInt()
        }
        return maxOf(requested, MINIMUM_FRAMES)
    }

    companion object {
        /**
         * Used when the receiver reports no latency of its own, which both
         * target receivers do. Measured working on each of them.
         */
        const val DEFAULT_MILLIS = 2_000

        /** Roughly 100 ms at 44.1 kHz — a dozen packets. */
        const val MINIMUM_FRAMES = 4_400

        fun fromName(name: String?): BufferDepth =
            entries.firstOrNull { it.name == name } ?: AUTOMATIC
    }
}
