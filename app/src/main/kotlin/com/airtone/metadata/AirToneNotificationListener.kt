package com.airtone.metadata

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService

/**
 * Does nothing with notifications.
 *
 * It exists only because `MediaSessionManager.getActiveSessions` requires the
 * caller to name an enabled `NotificationListenerService`, and that is the only
 * route to reading what other apps are playing. The permission is granted by
 * the user in system settings; there is no runtime-permission dialog for it.
 */
class AirToneNotificationListener : NotificationListenerService()

object NotificationAccess {

    fun componentName(context: Context) =
        ComponentName(context, AirToneNotificationListener::class.java)

    /** True when the user has enabled notification access for this app. */
    fun isGranted(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners",
        ).orEmpty()
        val component = componentName(context)
        return enabled.split(':').any {
            val parsed = ComponentName.unflattenFromString(it)
            parsed == component || parsed?.packageName == context.packageName
        }
    }

    /** The settings screen where the user grants it. */
    fun settingsIntent() = android.content.Intent(
        Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
    )
}
