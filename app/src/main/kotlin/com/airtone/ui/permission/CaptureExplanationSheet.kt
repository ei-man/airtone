package com.airtone.ui.permission

import android.os.Build
import androidx.compose.runtime.Composable
import com.airtone.R
import com.airtone.ui.AirToneSheet
import com.airtone.ui.SheetButtons
import com.airtone.ui.SheetHeading
import com.airtone.ui.SheetLine
import com.airtone.ui.SheetNote

/**
 * Explains, once, why Android's consent dialog says AirTone will capture the
 * screen: `MediaProjection` is the only way to record another app's audio, and
 * it has no audio-only variant.
 */
@Composable
fun CaptureExplanationSheet(
    onContinue: () -> Unit,
    onDismiss: () -> Unit,
) {
    AirToneSheet(onDismiss = onDismiss) { close ->
        SheetHeading(R.drawable.ic_line_screen, "Why screen sharing?")
        SheetLine(
            R.drawable.ic_line_wave,
            "Android requires **screen sharing** so AirTone can stream audio from your apps.",
        )
        SheetLine(
            R.drawable.ic_line_shield,
            "AirTone only captures audio. It **never sees your screen**.",
        )
        if (Build.VERSION.SDK_INT >= 34) {
            SheetLine(
                R.drawable.ic_line_apps,
                "If Android asks which app to share, **any app works**. You can pick the most recent one.",
            )
            SheetNote("Only your selection in AirTone controls which apps you hear.")
        }
        SheetButtons(
            confirm = "Continue",
            onConfirm = { close(onContinue) },
            dismiss = "Not now",
            onDismiss = { close(onDismiss) },
        )
    }
}
