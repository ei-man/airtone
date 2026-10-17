package com.airtone.model

/**
 * How far ahead of the receiver's playback point the stream is kept. Deeper
 * leaves more time for resends; shallower makes a pause in the source heard
 * sooner. Volume goes over RTSP, unaffected.
 *
 * No "automatic": SYNC sets the depth, and receivers never state their
 * capacity. `Audio-Latency` at RECORD is extra latency, not capacity.
 *
 * [DEFAULT] is two seconds, which every receiver tested plays. Deeper than a
 * receiver can hold is silently discarded.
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

    /** Frames to stay ahead by, floored at [MINIMUM_FRAMES] so resends can arrive. */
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
