package com.airtone.model

/**
 * A receiver the audio fan-out can feed.
 *
 * Timestamps count frames on the group clock. A sink must have accounted for
 * exactly [nextTimestamp] frames -- silence included -- when it is handed the
 * packet that carries that timestamp; that is what keeps every member of a
 * group playing the same frame at the same instant.
 */
interface AudioSink {
    val sampleRate: Int

    /** Frames the receiver holds before playing. Always a whole number of packets. */
    val targetLatencyFrames: Int

    val nextTimestamp: Int

    /** Sends silence until [nextTimestamp] reaches [target]. */
    fun primeTo(target: Int)

    fun sendFrames(pcm: ShortArray, frames: Int, rtpTimestamp: Int)

    companion object {
        /** Frames per packet. Fixed by RAOP; the group clock advances in this step. */
        const val FRAMES_PER_PACKET = 352
    }
}
