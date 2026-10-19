package com.airtone.streaming

import com.airtone.model.Capabilities
import com.airtone.model.Receiver
import org.junit.Assert.assertEquals
import org.junit.Test

/** [ReceiverLink]'s frame accounting, which fails silently when wrong. */
class ReceiverLinkTest {

    private fun link(): ReceiverLink = ReceiverLink(
        Receiver(
            id = "AABBCCDDEEFF@Living Room",
            displayName = "Living Room",
            host = "192.168.1.2",
            port = 7000,
            capabilities = Capabilities(),
            lastSeenAtMillis = 0L,
        ),
        volumeLevel = 20,
    )

    @Test
    fun rejoiningCountsTheFramesMissedAcrossTheIntWrap() {
        val link = link()

        // One packet's absence across the signed boundary: widening before
        // subtracting would report about -4.29 billion frames, not 352.
        val rejoined = Int.MIN_VALUE + 176
        link.noteDetached(rejoined - 352)
        link.noteRejoined(rejoined)
        assertEquals(352L, link.framesDropped)

        // And it accumulates across outages rather than being overwritten.
        link.noteDetached(-1000)
        link.noteRejoined(0)
        assertEquals(352L + 1000L, link.framesDropped)
    }

    @Test
    fun rejoiningWithoutHavingDetachedCostsNothing() {
        val link = link()

        // A receiver that joined mid-stream did not lose the audio that played
        // before it arrived, so a fresh join must not be charged for it.
        link.noteRejoined(1_000_000)
        assertEquals(0L, link.framesDropped)

        // Nor is a rejoin counted twice if it is reported again.
        link.noteDetached(0)
        link.noteRejoined(352)
        link.noteRejoined(700_000)
        assertEquals(352L, link.framesDropped)
    }
}
