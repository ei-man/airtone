package com.airtone.volumekeys

import android.content.Context
import android.content.Intent

/**
 * Play-distribution stub: the key filter needs an `AccessibilityService`, which
 * Play policy rules out, so none of that code is here. Where the keys miss our
 * session, `StolenVolumeKeyRedirect` forwards them while the phone is muted.
 * Re-asserting on a timer broke routing elsewhere, and audio focus would pause
 * the captured app.
 */
object VolumeKeyInterception {

    /** False in this distribution. */
    const val isSupported: Boolean = false

    fun isEnabled(context: Context): Boolean = false

    fun settingsIntent(): Intent? = null
}
