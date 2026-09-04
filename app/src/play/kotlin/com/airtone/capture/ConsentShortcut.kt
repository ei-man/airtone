package com.airtone.capture

import android.content.Context

/**
 * Play-distribution stub. The shortcut allows this package's `PROJECT_MEDIA`
 * app op, and a flow whose purpose is removing a consent dialog reads as
 * circumventing the permission framework, which Play policy covers. This build
 * contains none of it; `foss` has the implementation behind the same API.
 */
object ConsentShortcut {

    const val isSupported: Boolean = false

    fun isActive(context: Context): Boolean = false
}
