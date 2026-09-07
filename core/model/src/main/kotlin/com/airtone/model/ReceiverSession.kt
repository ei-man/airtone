package com.airtone.model

import java.io.Closeable

/** A live link to one receiver, whatever the protocol: an [AudioSink] with a volume. */
interface ReceiverSession : AudioSink, Closeable {
    /** Last level applied to the receiver, 0-100. */
    val volumeLevel: Int

    fun setVolumeLevel(level: Int)

    /** Packets handed to the network so far. */
    val packetsSent: Long

    val bytesSent: Long
}
