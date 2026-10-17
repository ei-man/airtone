package com.airtone.capture

import android.content.Context

/**
 * Play-distribution stub: Play policy reads removing a consent dialog as
 * circumventing permissions. `foss` has the implementation.
 */
object ConsentShortcut {

    const val isSupported: Boolean = false

    fun isActive(context: Context): Boolean = false
}
