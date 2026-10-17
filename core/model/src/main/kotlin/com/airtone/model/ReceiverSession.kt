package com.airtone.model

import java.io.Closeable

/** A live link to one receiver, whatever the protocol: an [AudioSink] with a volume. */
interface ReceiverSession : AudioSink, Closeable {
    val volumeLevel: Int

    fun setVolumeLevel(level: Int)

    val packetsSent: Long

    val bytesSent: Long
}
