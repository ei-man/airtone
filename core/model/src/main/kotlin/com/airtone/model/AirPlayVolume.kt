package com.airtone.model

import kotlin.math.roundToInt

/**
 * AirPlay's volume scale (-30..0 "dB", -144 for mute) to and from a 0-100
 * level, linearly.
 */
object AirPlayVolume {

    const val MIN_DB = -30f
    const val MAX_DB = 0f
    const val MUTE_DB = -144f

    /** Where a new speaker starts; low, as its first play is a bad time to be loud. */
    const val DEFAULT_LEVEL = 20

    /** 0 means mute. */
    fun levelToDecibels(level: Int): Float {
        val clamped = level.coerceIn(0, 100)
        if (clamped == 0) return MUTE_DB
        return MIN_DB + (MAX_DB - MIN_DB) * clamped / 100f
    }

    /** At or below [MIN_DB] reads as 0: some receivers report mute other ways. */
    fun decibelsToLevel(decibels: Float): Int {
        if (decibels <= MIN_DB) return 0
        if (decibels >= MAX_DB) return 100
        return ((decibels - MIN_DB) / (MAX_DB - MIN_DB) * 100f).roundToInt().coerceIn(0, 100)
    }

    fun isMuted(decibels: Float): Boolean = decibels <= MIN_DB
}
