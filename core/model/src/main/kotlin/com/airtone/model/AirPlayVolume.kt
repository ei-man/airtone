package com.airtone.model

/**
 * A 0-100 level on AirPlay's volume scale: -30..0 "dB", linearly, and -144 for
 * mute.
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
}
