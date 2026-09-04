package com.airtone.capture

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap

/** One entry in the app picker, with its icon already rasterised. */
data class InstalledApp(
    val packageName: String,
    val label: String,
    val icon: ImageBitmap,
)

/**
 * Launcher entries, not every package: the list is for a person to recognise
 * something in. Needs the `<queries>` element in the manifest, or package
 * visibility reduces the answer to this app alone.
 */
object InstalledApps {

    private const val ICON_PIXELS = 128

    fun load(context: Context): List<InstalledApp> {
        val packageManager = context.packageManager
        val launchable = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

        return packageManager.queryIntentActivities(launchable, PackageManager.MATCH_ALL)
            .asSequence()
            .map { it.activityInfo.applicationInfo }
            .filter { it.packageName != context.packageName }
            .distinctBy { it.packageName }
            .map { info ->
                InstalledApp(
                    packageName = info.packageName,
                    label = packageManager.getApplicationLabel(info).toString(),
                    // Rasterised here: an adaptive icon draws two layers through
                    // a mask, which is not work for a scroll.
                    icon = packageManager.getApplicationIcon(info)
                        .toBitmap(ICON_PIXELS, ICON_PIXELS)
                        .asImageBitmap(),
                )
            }
            .sortedBy { it.label.lowercase() }
            .toList()
    }

    /** The label for a remembered package, or null once it is gone. */
    fun labelOf(context: Context, packageName: String): String? = try {
        val packageManager = context.packageManager
        packageManager
            .getApplicationLabel(packageManager.getApplicationInfo(packageName, 0))
            .toString()
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}
