package com.airtone.protocol

import com.airtone.model.RtpClock
import org.junit.Assert.assertEquals
import org.junit.Test

/** The group clock's arithmetic, whose mistakes only show after hours. */
class RtpClockTest {

    @Test
    fun `buffer depths round down to whole packets`() {
        assertEquals(88_000, RtpClock.alignDown(88_200))
        assertEquals(88_000, RtpClock.alignDown(88_000))
        assertEquals(4_224, RtpClock.alignDown(4_400))
        assertEquals(0, RtpClock.alignDown(0))
    }

    @Test
    fun `a joiner reaches the group clock after exactly one buffer even across wrap`() {
        for (target in listOf(1_234_567, 100, Int.MIN_VALUE + 176)) {
            val start = RtpClock.joinStart(target, RtpClock.alignDown(88_200))
            assertEquals(target, start + 250 * RaopPackets.FRAMES_PER_PACKET)
            assertEquals(88_000, RtpClock.framesBetween(start, target))
            assertEquals(-88_000, RtpClock.framesBetween(target, start))
            assertEquals(0, RtpClock.framesBetween(target, target))
        }
    }
}
