package com.airtone.ui.permission

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/** Introduced in Android 13 (API 33); older releases allow notifications without asking. */
object NotificationPermission {

    // A plain string, as the platform constant is API 33.
    const val NAME: String = "android.permission.POST_NOTIFICATIONS"

    val isRequired: Boolean
        get() = Build.VERSION.SDK_INT >= 33

    fun isGranted(context: Context): Boolean =
        !isRequired ||
            ContextCompat.checkSelfPermission(context, NAME) == PackageManager.PERMISSION_GRANTED
}
