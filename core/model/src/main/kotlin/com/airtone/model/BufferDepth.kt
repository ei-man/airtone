package com.airtone.model

/**
 * How far ahead of the receiver's playback point the stream is kept: deeper
 * leaves more time for resends, shallower hears a pause in the source sooner.
 *
 * No "automatic": receivers never state their capacity, and audio deeper than
 * they hold is silently discarded. [DEFAULT] plays on every receiver tested.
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

        fun fromName(name: String?): BufferDepth =
            entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}
