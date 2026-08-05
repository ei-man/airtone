package com.airtone.volumekeys

import android.content.Context
import android.content.Intent

/**
 * Play-distribution stub.
 *
 * Global volume-key interception needs an `AccessibilityService`, and Play
 * policy restricts those to genuine accessibility tools. This build therefore
 * contains none of that code — not a disabled copy of it. Volume keys still
 * reach the receiver everywhere except while the app being captured is in the
 * foreground; see the routing table in AGENTS.md.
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
