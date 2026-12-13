package com.airtone.capture

import android.content.Context
import android.content.pm.PackageManager

sealed interface CaptureSource {
    data object SystemAudio : CaptureSource

    data class Apps(val packages: Set<String>) : CaptureSource {
        init {
            require(packages.isNotEmpty())
        }

        fun label(context: Context): String = if (packages.size == 1) {
            InstalledApps.labelOf(context, packages.single()) ?: "App unavailable"
        } else {
            "${packages.size} apps"
        }

        // Never widen a missing selection to the system mix.
        fun uidsOrNull(context: Context): Set<Int>? = try {
            packages.mapTo(mutableSetOf()) { context.packageManager.getApplicationInfo(it, 0).uid }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

    companion object {
        const val ALL_AUDIO_LABEL = "All audio"
    }
}

data class CaptureChoice(val source: CaptureSource, val recent: Set<String>)
