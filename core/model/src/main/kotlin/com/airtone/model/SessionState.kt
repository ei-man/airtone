package com.airtone.model

/** What the streaming session is currently doing. */
sealed interface SessionState {

    data object Idle : SessionState

    data class Connecting(val receiver: Receiver) : SessionState

    /**
     * The link died and is being rebuilt, with capture still running.
     *
     * Kept distinct from [Connecting] because the two mean opposite things to
     * the person holding the phone: connecting is something they just asked
     * for, reconnecting is their music having stopped for a reason they did
     * not cause. Saying so — and saying it is being handled — is the
     * difference between waiting and going to look for the problem.
     */
    data class Reconnecting(val receiver: Receiver, val attempt: Int) : SessionState

    data class Streaming(
        val receiver: Receiver,
        val codec: AudioCodec,
        /** The depth actually being held, which is what a person can judge. */
        val bufferFrames: Int,
        val sampleRate: Int,
    ) : SessionState

    /**
     * [isBusy] separates "another device is already streaming to this
     * receiver" from a genuine fault, because it is the one failure the user
     * can act on directly.
     *
     * [message] is written for the person reading it. [technicalDetail] is the
     * underlying exception text, shown only when technical details are switched
     * on — it is genuinely useful, and it is not something to put in front of
     * someone who wanted to play music.
     */
    data class Failed(
        val receiver: Receiver?,
        val message: String,
        val technicalDetail: String? = null,
        val isBusy: Boolean = false,
        val needsPassword: Boolean = false,
    ) : SessionState

    val activeReceiver: Receiver?
        get() = when (this) {
            is Connecting -> receiver
            is Reconnecting -> receiver
            is Streaming -> receiver
            else -> null
        }

    /** True while audio is, or is meant to be, flowing to a receiver. */
    val isActive: Boolean
        get() = this is Connecting || this is Reconnecting || this is Streaming
}
