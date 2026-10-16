package com.airtone.model

import org.junit.Assert.assertEquals
import org.junit.Test

class BufferDepthTest {

    private val rate = 44_100

    @Test
    fun `a depth is honoured exactly`() {
        assertEquals(22_050, BufferDepth.MILLIS_500.framesFor(rate))
        assertEquals(88_200, BufferDepth.SECONDS_2.framesFor(rate))
        assertEquals(176_400, BufferDepth.SECONDS_4.framesFor(rate))
    }

    @Test
    fun `an unknown or retired stored value falls back to two seconds`() {
        assertEquals(BufferDepth.SECONDS_2, BufferDepth.fromName(null))
        assertEquals(BufferDepth.SECONDS_2, BufferDepth.fromName("AUTOMATIC"))
        assertEquals(BufferDepth.MILLIS_500, BufferDepth.fromName("MILLIS_500"))
    }
}
