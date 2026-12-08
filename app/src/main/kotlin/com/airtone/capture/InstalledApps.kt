package com.airtone.capture

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/** One entry in the app picker, with its icon already rasterised. */
data class InstalledApp(
    val packageName: String,
    val label: String,
    val icon: ImageBitmap,
    val music: Boolean = false,
)

/**
 * Launcher entries, not every package: the list is for a person to recognise
 * something in. Needs the `<queries>` element in the manifest, or package
 * visibility reduces the answer to this app alone.
 */
object InstalledApps {

    private const val TAG = "AirTone"
    private const val ICON_PIXELS = 128
    private const val MUSIC_PLAYER = "android.intent.action.MUSIC_PLAYER"
    private const val MEDIA_BROWSER = "android.media.browse.MediaBrowserService"

    private val loaded = MutableStateFlow<List<InstalledApp>?>(null)
    private val loading = Mutex()

    /** The list from the last [refresh]; null until one finishes. */
    val apps: StateFlow<List<InstalledApp>?> = loaded.asStateFlow()

    /**
     * Reloads the list off the main thread, so the picker opens with it ready
     * (a full load takes a noticeable moment). A refresh already running is
     * enough.
     */
    suspend fun refresh(context: Context) {
        if (!loading.tryLock()) return
        try {
            val started = SystemClock.elapsedRealtime()
            val apps = withContext(Dispatchers.IO) { load(context.applicationContext) }
            loaded.value = apps
            Log.i(TAG, "app list: ${apps.size} apps in ${SystemClock.elapsedRealtime() - started} ms")
        } finally {
            loading.unlock()
        }
    }

    private fun load(context: Context): List<InstalledApp> {
        val packageManager = context.packageManager
        val launchable = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val music = musicPlayers(packageManager)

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
                    music = info.packageName in music,
                )
            }
            .sortedBy { it.label.lowercase() }
            .toList()
    }

    /**
     * Apps that call themselves music players and also serve their playback to
     * cars and watches, which leaves out tools that merely claim the category.
     */
    private fun musicPlayers(packageManager: PackageManager): Set<String> {
        val claims = listOf(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC),
            Intent(MUSIC_PLAYER),
        ).flatMap { packageManager.queryIntentActivities(it, PackageManager.MATCH_ALL) }
            .map { it.activityInfo.packageName }
        val plays = packageManager.queryIntentServices(Intent(MEDIA_BROWSER), PackageManager.MATCH_ALL)
            .map { it.serviceInfo.packageName }
        return claims.toSet() intersect plays.toSet()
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
