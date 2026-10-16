package com.airtone.streaming

import com.airtone.model.Capabilities
import com.airtone.model.Receiver
import com.airtone.protocol.ControlChannelClosedException
import com.airtone.protocol.ControlChannelSilentException
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two pieces of [ReceiverLink] that are arithmetic rather than plumbing.
 *
 * Both are reachable only through a real session on real hardware, and both
 * fail silently when they are wrong — a receiver that flaps forever, or a
 * dropped-frame figure four billion frames out once a day. Which is exactly
 * why the class carries no Android imports.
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
    ).also {
        // The rule measures how long the session survived, so it needs a
        // session that started just now.
        it.linkEstablishedAtNanos = System.nanoTime()
    }

    @Test
    fun controlSilenceIsToleratedOnlyAfterTheSecondShortLivedSession() {
        val link = link()
        val silence = ControlChannelSilentException("Living Room")

        assertFalse("one failure is a receiver that may simply have rebooted", link.noteControlSilenceFailure(silence))
        assertFalse(link.tolerateControlSilence)

        assertTrue("the second in a row is a pattern", link.noteControlSilenceFailure(silence))
        assertTrue(link.tolerateControlSilence)

        // Only the call that flipped it says so, so the log line appears once.
        assertFalse(link.noteControlSilenceFailure(silence))
    }

    @Test
    fun aHangUpCountsLikeSilence() {
        val link = link()
        val hangUp = ControlChannelClosedException("Living Room", IOException("EOF"))

        // A receiver that hangs up RTSP after every handshake but keeps playing
        // must not be reconnected to forever.
        assertFalse(link.noteControlSilenceFailure(hangUp))
        assertTrue(link.noteControlSilenceFailure(hangUp))
        assertTrue(link.tolerateControlSilence)
    }

    @Test
    fun onlyControlSilenceCountsAndALongLivedLinkResetsTheCount() {
        val link = link()
        val silence = ControlChannelSilentException("Living Room")

        // An ordinary socket failure is not evidence about the control channel.
        link.noteControlSilenceFailure(IOException("ECONNRESET"))
        assertEquals(0, link.controlSilenceFailures)

        link.noteControlSilenceFailure(silence)
        assertEquals(1, link.controlSilenceFailures)

        // A session that ran for hours before going quiet is not a flapping
        // link, and it clears whatever was counted before it.
        link.linkEstablishedAtNanos = System.nanoTime() - 4L * 3_600_000_000_000L
        assertFalse(link.noteControlSilenceFailure(silence))
        assertEquals(0, link.controlSilenceFailures)
        assertFalse(link.tolerateControlSilence)
    }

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
