package com.airtone.ui.permission

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Local network access, introduced in Android 17 (API 37).
 *
 * Discovery keeps reporting services without it, but every socket to a LAN
 * address is blocked (UDP `EPERM`, TCP timeout), so the failure surfaces much
 * later and looks like a network fault rather than a missing grant.
 */
object LocalNetworkPermission {

    // The constant is API 37; referencing it is safe on older releases because
    // it inlines to a plain string at compile time.
    const val NAME: String = "android.permission.ACCESS_LOCAL_NETWORK"

    /** Only enforced from API 37 onward. */
    val isRequired: Boolean
        get() = Build.VERSION.SDK_INT >= 37

    fun isGranted(context: Context): Boolean =
        !isRequired ||
            ContextCompat.checkSelfPermission(context, NAME) == PackageManager.PERMISSION_GRANTED
}
