package com.airtone.model

import kotlin.math.roundToInt

/**
 * Conversion between AirPlay's volume scale and a 0-100 level.
 *
 * AirPlay expresses volume in dB over a usable range of -30..0, with a special
 * value of -144 meaning muted. That is not a real decibel measurement of
 * anything; it is simply the scale receivers agreed on, and the mapping to a
 * percentage is linear across it.
 *
 * Kept in the pure-JVM module so the arithmetic is testable without a device,
 * because an off-by-one here is the difference between "silent" and "full
 * volume" on someone's speakers.
 */
object AirPlayVolume {

    /** Quietest audible level. */
    const val MIN_DB = -30f

    /** Loudest level. */
    const val MAX_DB = 0f

    /** Sentinel meaning muted; not a point on the usable scale. */
    const val MUTE_DB = -144f

    /**
     * Where a speaker the app has never streamed to starts.
     *
     * The one default there is: the slider shows it, and a session opens at
     * whatever the slider shows. Kept conservative, because the first time a
     * speaker plays is the worst time to discover it was set loud.
     */
    const val DEFAULT_LEVEL = 20

    /** Converts a 0-100 level to the dB value to send. 0 means mute. */
    fun levelToDecibels(level: Int): Float {
        val clamped = level.coerceIn(0, 100)
        if (clamped == 0) return MUTE_DB
        return MIN_DB + (MAX_DB - MIN_DB) * clamped / 100f
    }

    /**
     * Converts a receiver's reported dB back to a 0-100 level.
     *
     * Anything at or below [MIN_DB] reads as 0: receivers report mute as -144,
     * but some report other out-of-range values when muted by other means.
     */
    fun decibelsToLevel(decibels: Float): Int {
        if (decibels <= MIN_DB) return 0
        if (decibels >= MAX_DB) return 100
        return ((decibels - MIN_DB) / (MAX_DB - MIN_DB) * 100f).roundToInt().coerceIn(0, 100)
    }

    /** True if [decibels] represents mute rather than a level. */
    fun isMuted(decibels: Float): Boolean = decibels <= MIN_DB
}
