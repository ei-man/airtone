package com.airtone.model

/**
 * One receiver's place in the session.
 *
 * A session can hold several of these at once and they do not move in step: a
 * speaker can be reconnecting while the others play, and one that fails does
 * not end the session for the rest.
 */
data class ReceiverStatus(
    val receiver: Receiver,
    val stage: Stage,
    /** The format negotiated with this receiver; null until its handshake finishes. */
    val codec: AudioCodec?,
) {
    /** True while this receiver is, or is meant to be, playing. */
    val isLive: Boolean get() = stage !is Stage.Failed

    sealed interface Stage {

        data object Connecting : Stage

        data object Streaming : Stage

        /**
         * The link died and is being rebuilt, with capture still running.
         *
         * Kept distinct from [Connecting] because the two mean opposite things to
         * the person holding the phone: connecting is something they just asked
         * for, reconnecting is their music having stopped for a reason they did
         * not cause. Saying so — and saying it is being handled — is the
         * difference between waiting and going to look for the problem.
         */
        data class Reconnecting(val attempt: Int) : Stage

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
            val message: String,
            val technicalDetail: String? = null,
            val isBusy: Boolean = false,
            val needsPassword: Boolean = false,
        ) : Stage
    }
}

/** What the streaming session is currently doing. */
sealed interface SessionState {

    /** Every receiver the session is holding, in the order they were added. */
    val receivers: List<ReceiverStatus> get() = emptyList()

    /** True while audio is, or is meant to be, flowing to at least one receiver. */
    val isActive: Boolean get() = this is Active

    /**
     * The receivers that have not failed.
     *
     * These accessors deliberately return [ReceiverStatus] and not [Receiver]:
     * the banner, the notification and the list all need the stage as well as
     * the device, and a parallel bare-receiver accessor is the one somebody
     * reaches for by accident and then renders without a state.
     */
    val activeReceivers: List<ReceiverStatus> get() = receivers.filter { it.isLive }

    val streamingReceivers: List<ReceiverStatus>
        get() = receivers.filter { it.stage is ReceiverStatus.Stage.Streaming }

    val failedReceivers: List<ReceiverStatus>
        get() = receivers.filter { it.stage is ReceiverStatus.Stage.Failed }

    fun statusFor(receiverId: String): ReceiverStatus? =
        receivers.firstOrNull { it.receiver.id == receiverId }

    data object Idle : SessionState

    /**
     * Capture is running and every receiver in [receivers] is somewhere between
     * connecting and playing.
     *
     * The depth and the rate sit here rather than on each receiver because they
     * describe the stream, not the link: there is one packet, stamped once, and
     * every receiver holds it to the same depth.
     */
    data class Active(
        override val receivers: List<ReceiverStatus>,
        /**
         * The depth actually being held, which is what a person can judge. Null
         * until the first handshake has answered and there is a real figure.
         */
        val bufferFrames: Int?,
        val sampleRate: Int,
    ) : SessionState

    /**
     * The session as a whole could not start or could not go on — capture was
     * refused, or the last remaining receiver went away.
     *
     * A single receiver failing out of several is not this; that is
     * [ReceiverStatus.Stage.Failed] inside a still-[Active] session.
     */
    data class Failed(
        val receiver: Receiver?,
        val message: String,
        val technicalDetail: String? = null,
        val isBusy: Boolean = false,
        val needsPassword: Boolean = false,
    ) : SessionState
}
