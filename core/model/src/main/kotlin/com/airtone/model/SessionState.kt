package com.airtone.model

/** One receiver's place in the session; each moves through its stages alone. */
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
         * The link died and is being rebuilt. Not [Connecting]: the user didn't
         * ask for this, and should know it is being handled.
         */
        data class Reconnecting(val attempt: Int) : Stage

        /**
         * [isBusy]: another device is streaming to it, which the user can act on.
         * [technicalDetail] is the exception text, shown only in Advanced mode.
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

    /** The receivers that have not failed, with their stages. */
    val activeReceivers: List<ReceiverStatus> get() = receivers.filter { it.isLive }

    val streamingReceivers: List<ReceiverStatus>
        get() = receivers.filter { it.stage is ReceiverStatus.Stage.Streaming }

    val failedReceivers: List<ReceiverStatus>
        get() = receivers.filter { it.stage is ReceiverStatus.Stage.Failed }

    fun statusFor(receiverId: String): ReceiverStatus? =
        receivers.firstOrNull { it.receiver.id == receiverId }

    data object Idle : SessionState

    /** Capture is running. Depth and rate are the stream's, shared by every receiver. */
    data class Active(
        override val receivers: List<ReceiverStatus>,
        /** The depth actually held; null until the first handshake answers. */
        val bufferFrames: Int?,
        val sampleRate: Int,
    ) : SessionState

    /**
     * The whole session failed: capture refused, or the last receiver gone. One
     * receiver failing is [ReceiverStatus.Stage.Failed].
     */
    data class Failed(
        val receiver: Receiver?,
        val message: String,
        val technicalDetail: String? = null,
        val isBusy: Boolean = false,
        val needsPassword: Boolean = false,
    ) : SessionState
}
