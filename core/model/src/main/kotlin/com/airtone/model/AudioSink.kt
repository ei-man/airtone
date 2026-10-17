package com.airtone.model

/**
 * A receiver the audio fan-out feeds. When handed the packet stamped
 * [nextTimestamp], a sink must have sent exactly that many frames, silence
 * included, which keeps a group in step.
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
