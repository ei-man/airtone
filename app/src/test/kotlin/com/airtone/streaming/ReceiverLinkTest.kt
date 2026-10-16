package com.airtone.streaming

import com.airtone.model.Capabilities
import com.airtone.model.Receiver
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The piece of [ReceiverLink] that is arithmetic rather than plumbing. It is
 * reachable only through a real session on real hardware, and fails silently
 * when wrong — a dropped-frame figure four billion frames out once a day.
 */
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
    )

    @Test
    fun rejoiningCountsTheFramesMissedAcrossTheIntWrap() {
        val link = link()

        // One packet's worth of absence straddling the signed boundary, which
        // the 32-bit group counter crosses every 13.5 hours. Written as
        // "rejoined, minus one packet" so the answer is not in doubt: the
        // detach point is a large positive number and the rejoin a large
        // negative one, and widening either before subtracting would report
        // roughly -4.29 billion frames instead of 352.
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
