package com.airtone.model

import java.io.Closeable
import java.io.IOException

/** A live link to one receiver, whatever the protocol: an [AudioSink] with a volume. */
interface ReceiverSession : AudioSink, Closeable {
    val volumeLevel: Int

    fun setVolumeLevel(level: Int)

    /**
     * What is captured, shown as playing. Protocols that only take it at the
     * handshake ignore a change and show it from the next one.
     */
    fun setSourceName(name: String) = Unit

    val packetsSent: Long

    val bytesSent: Long

    fun stats(receiver: Receiver, reconnects: Int, framesDropped: Long): ReceiverStats = ReceiverStats(
        receiver = receiver,
        codec = receiver.defaultCodec,
        packetsSent = packetsSent,
        bytesSent = bytesSent,
        reconnects = reconnects,
        framesDropped = framesDropped,
    )
}

/**
 * The receiver ended the session itself while still answering: another device
 * took it over, or someone stopped it there. Not reconnected, as that would
 * take it back.
 */
class ReceiverHungUpException(receiverName: String, cause: Throwable? = null) :
    IOException("$receiverName ended the session", cause)
