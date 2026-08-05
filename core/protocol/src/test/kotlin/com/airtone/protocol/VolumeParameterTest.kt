package com.airtone.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Receivers are inconsistent about spacing, case and decimal formatting in
 * parameter bodies, and a failed parse silently leaves the slider showing a
 * stale value.
 */
class VolumeParameterTest {

    @Test
    fun parsesTheFormatReceiversActuallySend() {
        assertEquals(-15f, parseVolumeParameter("volume: -15.000000\r\n")!!, 0.001f)
    }

    @Test
    fun toleratesSpacingAndCaseVariation() {
        assertEquals(-20f, parseVolumeParameter("volume:-20.0")!!, 0.001f)
        assertEquals(-20f, parseVolumeParameter("Volume:  -20.0  \r\n")!!, 0.001f)
        assertEquals(-20f, parseVolumeParameter("  volume: -20.0")!!, 0.001f)
    }

    @Test
    fun findsVolumeAmongOtherParameters() {
        val body = "progress: 100/200/300\r\nvolume: -7.5\r\nsomething: else\r\n"
        assertEquals(-7.5f, parseVolumeParameter(body)!!, 0.001f)
    }

    @Test
    fun handlesMuteAndMaximum() {
        assertEquals(-144f, parseVolumeParameter("volume: -144.000000")!!, 0.001f)
        assertEquals(0f, parseVolumeParameter("volume: 0.000000")!!, 0.001f)
    }

    /** A missing or malformed value must read as unknown, not as zero. */
    @Test
    fun returnsNullWhenAbsentOrUnparseable() {
        assertNull(parseVolumeParameter(""))
        assertNull(parseVolumeParameter("progress: 1/2/3\r\n"))
        assertNull(parseVolumeParameter("volume: loud\r\n"))
        assertNull(parseVolumeParameter("volume:\r\n"))
    }

    /** `volumes:` is a different parameter and must not match. */
    @Test
    fun doesNotMatchSimilarlyNamedParameters() {
        assertNull(parseVolumeParameter("volumes: -10.0\r\n"))
    }
}
