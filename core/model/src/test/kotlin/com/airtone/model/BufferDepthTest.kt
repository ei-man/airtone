package com.airtone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BufferDepthTest {

    private val rate = 44_100

    /** 2 s, which is what the target hardware reports. */
    private val advertised = 88_200

    @Test
    fun `automatic takes the receiver at its word`() {
        assertEquals(advertised, BufferDepth.AUTOMATIC.framesFor(rate, advertised))
    }

    @Test
    fun `an explicit depth is honoured exactly`() {
        assertEquals(44_100, BufferDepth.SECONDS_1.framesFor(rate, advertised))
        assertEquals(22_050, BufferDepth.MILLIS_500.framesFor(rate, advertised))
    }

    /**
     * The depth is the sender's to choose — the SYNC packet decides which frame
     * plays when — so an explicit choice is not capped by what the receiver
     * happened to report. Measured: neither target receiver reports anything at
     * all, so `advertised` here is our own fallback, not the receiver's word.
     */
    @Test
    fun `an explicit depth is not capped by what the receiver reported`() {
        val shallow = 11_025 // the 250 ms fallback both target receivers land on
        assertEquals(176_400, BufferDepth.SECONDS_4.framesFor(rate, shallow))
        assertEquals(88_200, BufferDepth.SECONDS_2.framesFor(rate, shallow))
    }

    @Test
    fun `a receiver advertising almost nothing still leaves room to retransmit`() {
        val stingy = 500
        val frames = BufferDepth.AUTOMATIC.framesFor(rate, stingy)
        assertEquals(BufferDepth.MINIMUM_FRAMES, frames)
        assertTrue(
            "must be at least a few packets deep",
            frames > 4 * 352,
        )
    }

    @Test
    fun `an unknown stored value falls back to automatic`() {
        assertEquals(BufferDepth.AUTOMATIC, BufferDepth.fromName(null))
        assertEquals(BufferDepth.AUTOMATIC, BufferDepth.fromName("SECONDS_8"))
        assertEquals(BufferDepth.SECONDS_2, BufferDepth.fromName("SECONDS_2"))
    }
}
