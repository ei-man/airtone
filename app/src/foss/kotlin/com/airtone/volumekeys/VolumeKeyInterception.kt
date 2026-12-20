package com.airtone.volumekeys

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings

object VolumeKeyInterception {

    const val isSupported: Boolean = true

    fun componentName(context: Context) =
        ComponentName(context, VolumeKeyAccessibilityService::class.java)

    /** True once the user has enabled the service in system settings. */
    fun isEnabled(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty()
        val component = componentName(context)
        return enabled.split(':').any {
            ComponentName.unflattenFromString(it) == component
        }
    }

    fun settingsIntent(): Intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
}
