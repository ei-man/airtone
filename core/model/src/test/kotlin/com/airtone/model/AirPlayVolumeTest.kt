package com.airtone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An error here is the difference between silence and full volume on someone's
 * speakers, so the boundaries are pinned explicitly.
 */
class AirPlayVolumeTest {

    /**
     * The audible scale spans levels 1-100. -30 dB itself is never sent: level
     * 0 is mute, so the quietest audible step lands just above the floor.
     */
    @Test
    fun mapsLevelToTheUsableDecibelRange() {
        assertEquals(-29.7f, AirPlayVolume.levelToDecibels(1), 0.001f)
        assertEquals(-15f, AirPlayVolume.levelToDecibels(50), 0.001f)
        assertEquals(0f, AirPlayVolume.levelToDecibels(100), 0.001f)
    }

    /** Zero is mute, which is a sentinel rather than the bottom of the scale. */
    @Test
    fun levelZeroIsMuteNotMinimum() {
        assertEquals(AirPlayVolume.MUTE_DB, AirPlayVolume.levelToDecibels(0), 0.001f)
        // 1% must be an audible level, not mute.
        assertTrue(AirPlayVolume.levelToDecibels(1) > AirPlayVolume.MIN_DB)
    }

    @Test
    fun clampsOutOfRangeLevels() {
        assertEquals(AirPlayVolume.MUTE_DB, AirPlayVolume.levelToDecibels(-10), 0.001f)
        assertEquals(0f, AirPlayVolume.levelToDecibels(1000), 0.001f)
    }
}
