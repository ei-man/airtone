package com.airtone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverTest {

    private val renderer = DlnaEndpoint(
        udn = "uuid:1",
        descriptionUrl = "http://10.0.0.2:1400/xml/device_description.xml",
        avTransportUrl = "http://10.0.0.2:1400/MediaRenderer/AVTransport/Control",
        renderingControlUrl = null,
        model = "One",
        manufacturer = "Sonos",
    )

    private fun airplay(dlna: DlnaEndpoint? = null, preferred: Protocol = Protocol.AIRPLAY) = Receiver(
        id = "AABBCCDDEEFF@Gym",
        displayName = "Gym",
        host = "10.0.0.2",
        port = 7000,
        capabilities = Capabilities(codecs = setOf(AudioCodec.ALAC), sampleRate = 48000, requiresPassword = true),
        lastSeenAtMillis = 0L,
        dlna = dlna,
        preferredProtocol = preferred,
    )

    @Test
    fun `airplay is the default for a receiver that speaks both`() {
        val receiver = airplay(dlna = renderer)
        assertEquals(setOf(Protocol.AIRPLAY, Protocol.DLNA), receiver.protocols)
        assertEquals(Protocol.AIRPLAY, receiver.protocol)
        assertTrue(receiver.requiresPassword)
        assertEquals(48000, receiver.preferredSampleRate)
        assertFalse(receiver.canStreamAt(44100))
    }

    @Test
    fun `choosing dlna changes what the receiver needs`() {
        val receiver = airplay(dlna = renderer).withProtocol(Protocol.DLNA)
        assertEquals(Protocol.DLNA, receiver.protocol)
        assertFalse(receiver.requiresPassword)
        assertTrue(receiver.canStreamAt(44100))
        assertEquals(44100, receiver.preferredSampleRate)
        assertEquals(AudioCodec.PCM, receiver.defaultCodec)
        assertNull(receiver.unsupportedReason)
    }

    @Test
    fun `a choice the receiver cannot honour falls back`() {
        assertEquals(Protocol.AIRPLAY, airplay(preferred = Protocol.DLNA).protocol)
        val only = Receiver("uuid:1", "Gym", "10.0.0.2", 0, Capabilities(), 0L, renderer, Protocol.AIRPLAY)
        assertEquals(setOf(Protocol.DLNA), only.protocols)
        assertEquals(Protocol.DLNA, only.protocol)
        assertEquals("One", only.model)
    }

    @Test
    fun `withProtocol keeps the same instance when nothing changes`() {
        val receiver = airplay(dlna = renderer)
        assertTrue(receiver === receiver.withProtocol(null))
        assertTrue(receiver === receiver.withProtocol(Protocol.AIRPLAY))
    }
}
