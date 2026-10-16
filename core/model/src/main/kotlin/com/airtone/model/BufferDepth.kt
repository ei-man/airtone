package com.airtone.model

/**
 * How far ahead of the receiver's playback point the stream is kept.
 *
 * Deeper means a lost packet has more time to be retransmitted before the gap
 * reaches the speaker, and it is also what sizes the retransmit ring; shallower
 * means a pause or skip in the source app is heard sooner. Volume is not
 * affected: it goes over RTSP, outside the audio timeline.
 *
 * ### Why there is no "automatic"
 *
 * The depth is ours to choose. A SYNC packet tells the receiver which frame to
 * play at which instant, so whatever gap we put between that frame and the
 * newest one we have sent *is* the buffer depth. The receiver has no say in it
 * beyond the capacity of its own buffer, which it never states. Where a
 * receiver sends `Audio-Latency` at RECORD it is latency to add on top, not a
 * capacity (shairport-sync sends 11025 frames, 250 ms).
 *
 * [DEFAULT] is two seconds because every receiver tested plays it. Audio
 * timestamped further ahead than a receiver can hold may be discarded,
 * silently, which is why the deeper option is offered as something to try
 * rather than assume.
 */
enum class BufferDepth(
    val millis: Int,
    val label: String,
) {
    MILLIS_500(500, "500 ms"),
    SECONDS_1(1_000, "1 second"),
    SECONDS_2(2_000, "2 seconds"),
    SECONDS_4(4_000, "4 seconds"),
    ;

    /**
     * Frames to stay ahead by, floored at [MINIMUM_FRAMES]: below a few packets
     * there is no time left for a retransmission to arrive.
     */
    fun framesFor(sampleRate: Int): Int =
        maxOf((millis.toLong() * sampleRate / 1000).toInt(), MINIMUM_FRAMES)

    companion object {
        val DEFAULT = SECONDS_2

        /** Roughly 100 ms at 44.1 kHz — a dozen packets. */
        const val MINIMUM_FRAMES = 4_400

        /** Anything unknown reads as [DEFAULT]. */
        fun fromName(name: String?): BufferDepth =
            entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}
