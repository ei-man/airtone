package com.airtone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectWindowTest {

    @Test
    fun `an unknown stored value falls back to five minutes`() {
        assertEquals(ReconnectWindow.MINUTES_5, ReconnectWindow.fromName(null))
        assertEquals(ReconnectWindow.MINUTES_5, ReconnectWindow.fromName("HOURS_2"))
        assertEquals(ReconnectWindow.MINUTE_1, ReconnectWindow.fromName("MINUTE_1"))
    }

    @Test
    fun `only the open-ended option has no deadline`() {
        assertNull(ReconnectWindow.UNTIL_STOPPED.seconds)
        ReconnectWindow.entries.filter { it != ReconnectWindow.UNTIL_STOPPED }.forEach {
            assertTrue(it.name, it.seconds!! > 0)
        }
    }
}
