package com.airtone.model

import java.io.Closeable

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
}
