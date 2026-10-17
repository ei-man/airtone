package com.airtone.capture

import android.app.AppOpsManager
import android.content.Context
import android.os.Process

/**
 * Side-loaded build: with the `PROJECT_MEDIA` app op allowed, the consent
 * request returns at once. Only shell can set it; reading it is public.
 */
object ConsentShortcut {

    const val isSupported: Boolean = true

    private const val OP_PROJECT_MEDIA = "android:project_media"

    fun isActive(context: Context): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        // checkOpNoThrow, not unsafeCheckOpNoThrow: API 37 deprecated the
        // unsafe* family and kept this one.
        return appOps.checkOpNoThrow(
            OP_PROJECT_MEDIA,
            Process.myUid(),
            context.packageName,
        ) == AppOpsManager.MODE_ALLOWED
    }

    /** Built from the running package, so debug and release each get their own. */
    fun command(context: Context): String =
        "adb shell cmd appops set ${context.packageName} PROJECT_MEDIA allow"

    fun undoCommand(context: Context): String =
        "adb shell cmd appops set ${context.packageName} PROJECT_MEDIA default"
}
