package com.airtone.model

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * `am` strings from real hardware or Apple's documented form. Above all,
 * anything unrecognised must land on [ReceiverKind.SPEAKER].
 */
class ReceiverKindTest {

    private fun kind(model: String?, name: String = "Bedroom") =
        ReceiverKind.infer(model, name)

    @Test
    fun readsAppleModelIdentifiers() {
        assertEquals(ReceiverKind.TELEVISION, kind("AppleTV5,3"))
        assertEquals(ReceiverKind.TELEVISION, kind("AppleTV14,1"))
        assertEquals(ReceiverKind.COMPUTER, kind("MacBookPro18,3"))
        assertEquals(ReceiverKind.COMPUTER, kind("Macmini8,1"))
        assertEquals(ReceiverKind.COMPUTER, kind("iMac21,1"))
        assertEquals(ReceiverKind.COMPUTER, kind("Mac14,3"))
        // A HomePod, and an AirPort Express: speakers by any useful reading.
        assertEquals(ReceiverKind.SPEAKER, kind("AudioAccessory5,1"))
        assertEquals(ReceiverKind.SPEAKER, kind("AirPort10,115"))
    }

    /** The Denon under test advertises exactly this. */
    @Test
    fun readsAvReceiverModels() {
        assertEquals(ReceiverKind.AV_RECEIVER, kind("Denon AVC-X3800H"))
        assertEquals(ReceiverKind.AV_RECEIVER, kind("AVR-X3800H"))
        assertEquals(ReceiverKind.AV_RECEIVER, kind("Marantz SR6015"))
    }

    /** The Sonos One sends "One", which says nothing; the default has to hold. */
    @Test
    fun fallsBackToSpeakerForUninformativeModels() {
        assertEquals(ReceiverKind.SPEAKER, kind("One"))
        assertEquals(ReceiverKind.SPEAKER, kind("Sonos One"))
        assertEquals(ReceiverKind.SPEAKER, kind(null))
        assertEquals(ReceiverKind.SPEAKER, kind(""))
    }

    @Test
    fun fallsBackToTheFriendlyNameWhenTheModelSaysNothing() {
        assertEquals(ReceiverKind.TELEVISION, kind(null, "Living Room TV"))
        assertEquals(ReceiverKind.COMPUTER, kind("", "Work laptop"))
        assertEquals(ReceiverKind.AV_RECEIVER, kind(null, "Denon"))
        assertEquals(ReceiverKind.SPEAKER, kind(null, "Kitchen"))
    }

    /** The model is the manufacturer's word and outranks whatever it was named. */
    @Test
    fun theModelWinsOverTheName() {
        assertEquals(ReceiverKind.TELEVISION, kind("AppleTV6,2", "Big Speaker"))
    }

    /** "tv" only as a whole word: "HDTV" is missed, but a substring would misfire. */
    @Test
    fun readsTvAsAWordOnly() {
        assertEquals(ReceiverKind.TELEVISION, kind(null, "TV"))
        assertEquals(ReceiverKind.TELEVISION, kind(null, "Apple TV"))
        assertEquals(ReceiverKind.TELEVISION, kind(null, "tv-wohnzimmer"))
        assertEquals(ReceiverKind.SPEAKER, kind(null, "Multvox"))
    }

    /** Software receivers only ever run on a general-purpose machine. */
    @Test
    fun recognisesSoftwareReceivers() {
        assertEquals(ReceiverKind.COMPUTER, kind("ShairportSync"))
        assertEquals(ReceiverKind.COMPUTER, kind("Shairport Sync"))
        assertEquals(ReceiverKind.COMPUTER, kind(null, "Raspberry Pi"))
    }

    @Test
    fun receiverExposesItsOwnKind() {
        val receiver = Receiver(
            id = "b8e93791ffff@Study",
            displayName = "Study",
            host = "192.168.1.40",
            port = 7000,
            capabilities = Capabilities(model = "AppleTV5,3"),
            lastSeenAtMillis = 0L,
        )
        assertEquals(ReceiverKind.TELEVISION, receiver.kind)
    }
}
