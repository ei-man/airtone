package com.airtone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReconnectWindowTest {

    @Test
    fun `storage round-trips, with zero standing for no limit`() {
        listOf(ReconnectWindow(90), ReconnectWindow(null), ReconnectWindow.DEFAULT).forEach {
            assertEquals(it, ReconnectWindow.fromStored(it.stored))
        }
        assertNull(ReconnectWindow.fromStored(0).seconds)
    }

    @Test
    fun `nothing stored, or nonsense, falls back to five minutes`() {
        assertEquals(ReconnectWindow.DEFAULT, ReconnectWindow.fromStored(null))
        assertEquals(ReconnectWindow.DEFAULT, ReconnectWindow.fromStored(-7))
    }
}
