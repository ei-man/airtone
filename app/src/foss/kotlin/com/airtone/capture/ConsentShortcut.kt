package com.airtone.capture

import android.app.AppOpsManager
import android.content.Context
import android.os.Process

/**
 * Side-loaded distribution: the capture prompt can be turned off.
 *
 * With the `PROJECT_MEDIA` app op allowed for this package, the permission
 * activity returns `RESULT_OK` without drawing, and the existing consent
 * request simply comes back instantly. Only a shell-privileged caller can set
 * it — writing an op needs `MANAGE_APP_OPS_MODES`, checked server-side — but
 * reading it is public API, which is what lets the row state the truth.
 */
object ConsentShortcut {

    const val isSupported: Boolean = true

    private const val OP_PROJECT_MEDIA = "android:project_media"

    fun isActive(context: Context): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        // checkOpNoThrow, not unsafeCheckOpNoThrow: API 37 deprecated the
        // unsafe* family and left this one, reversing the older advice.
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
