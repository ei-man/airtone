package com.airtone.model

/** One receiver's place in the session; each moves through its stages alone. */
data class ReceiverStatus(
    val receiver: Receiver,
    val stage: Stage,
) {
    /** True while this receiver is, or is meant to be, playing. */
    val isLive: Boolean get() = stage !is Stage.Failed

    /** Automatic recovery keeps the transport. An explicit retry takes the latest selection. */
    fun forSelection(discovered: Receiver): Receiver =
        if (isLive) receiver.refreshedFrom(discovered) else discovered.copy(id = receiver.id)

    sealed interface Stage {

        data object Connecting : Stage

        data object Streaming : Stage

        /**
         * The link died and is being rebuilt. Not [Connecting]: the user didn't
         * ask for this, and should know it is being handled. [givesUpAt] is on
         * the `elapsedRealtime` clock; null while unknown or with no limit.
         */
        data class Reconnecting(val attempt: Int, val givesUpAt: Long? = null) : Stage

        /**
         * [isBusy]: another device is streaming to it, or took it over, which the user can act on.
         * [technicalDetail] is the exception text, shown only in Detailed mode.
         */
        data class Failed(
            val message: String,
            val technicalDetail: String? = null,
            val isBusy: Boolean = false,
            val needsPassword: Boolean = false,
            val fix: Fix? = null,
        ) : Stage
    }
}

sealed interface SessionState {

    /** Every receiver the session is holding, in the order they were added. */
    val receivers: List<ReceiverStatus> get() = emptyList()

    fun compatibleWith(receiver: Receiver): Boolean =
        this !is Active || receiver.canStreamAt(sampleRate)

    val isActive: Boolean get() = this is Active

    val activeReceivers: List<ReceiverStatus> get() = receivers.filter { it.isLive }

    val streamingReceivers: List<ReceiverStatus>
        get() = receivers.filter { it.stage is ReceiverStatus.Stage.Streaming }

    val failedReceivers: List<ReceiverStatus>
        get() = receivers.filter { it.stage is ReceiverStatus.Stage.Failed }

    fun statusFor(receiverId: String): ReceiverStatus? =
        receivers.firstOrNull { it.receiver.id == receiverId }

    fun statusFor(receiver: Receiver): ReceiverStatus? =
        receivers.firstOrNull { it.receiver.sameSpeakerAs(receiver) }

    data object Idle : SessionState

    /** No audio is being captured. Android's grant remains valid until stopped or expired. */
    data class Sharing(val untilElapsedMillis: Long?) : SessionState

    /** Capture is running. Depth and rate are the stream's, shared by every receiver. */
    data class Active(
        override val receivers: List<ReceiverStatus>,
        /** The depth actually held; null until the first handshake answers. */
        val bufferFrames: Int?,
        val sampleRate: Int,
    ) : SessionState

    /**
     * The whole session failed: capture refused, or the last receiver gone,
     * with [failure] the one to show. [receiver] is null when no speaker is to
     * blame, so there is nothing to retry.
     */
    data class Failed(
        val receiver: Receiver?,
        val failure: ReceiverStatus.Stage.Failed,
    ) : SessionState
}

/** A setting on the phone that clears a failure, offered beside its message. */
enum class Fix {
    /** A VPN carries the traffic to the speaker. */
    VPN,

    /** The phone itself is off the Wi-Fi. */
    WIFI,

    /** The local-network permission is missing. */
    LOCAL_NETWORK,

    /** The microphone permission (app-audio capture) was refused. */
    MICROPHONE,
}
