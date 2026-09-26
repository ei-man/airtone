package com.airtone.volumekeys

import android.content.Context
import android.content.Intent

/**
 * Play-distribution stub.
 *
 * Global volume-key interception needs an `AccessibilityService`, and Play
 * policy restricts those to genuine accessibility tools. This build therefore
 * contains none of that code — not a disabled copy of it.
 *
 * Volume keys still reach the receiver from AirTone itself, the launcher and
 * the lock screen. Where they do not -- the app being captured is in the
 * foreground and takes them itself, or its session has climbed above ours --
 * `StolenVolumeKeyRedirect` catches the change to the phone's volume and
 * forwards it, as long as the phone is being held muted. Re-asserting our
 * session on a timer was tried and made it worse — it did not reclaim the keys
 * and broke routing everywhere it had been working — and audio focus is not an
 * answer either, since taking it would pause the very app being captured.
 *
 * The `foss` source set provides the working implementation behind the same
 * API, so nothing outside this package needs to know which build it is in.
 */
object VolumeKeyInterception {

    /** False in this distribution. */
    const val isSupported: Boolean = false

    fun isEnabled(context: Context): Boolean = false

    fun settingsIntent(): Intent? = null
}
