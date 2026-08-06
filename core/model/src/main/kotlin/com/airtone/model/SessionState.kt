package com.airtone.model

/** What the streaming session is currently doing. */
sealed interface SessionState {

    data object Idle : SessionState

    data class Connecting(val receiver: Receiver) : SessionState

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
     */
    data class Failed(
        val receiver: Receiver?,
        val message: String,
        val isBusy: Boolean = false,
        val needsPassword: Boolean = false,
    ) : SessionState

    val activeReceiver: Receiver?
        get() = when (this) {
            is Connecting -> receiver
            is Streaming -> receiver
            else -> null
        }
}
