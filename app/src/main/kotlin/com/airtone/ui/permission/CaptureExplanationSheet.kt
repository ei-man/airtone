package com.airtone.ui.permission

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
    receiverName: String,
    onContinue: () -> Unit,
    onDismiss: () -> Unit,
) {
    AirToneSheet(onDismiss = onDismiss) { close ->
        SheetHeading(R.drawable.ic_line_screen, "Android will ask about your screen")
        SheetLine(
            R.drawable.ic_line_wave,
            "AirTone plays your apps' sound on **$receiverName**.",
        )
        SheetLine(
            R.drawable.ic_line_screen,
            "Android hands that over through its **screen recording** prompt, which comes next.",
        )
        SheetLine(
            R.drawable.ic_line_shield,
            "AirTone **never sees** your screen.",
        )
        SheetNote("Android asks when you start a new sharing session.")
        SheetButtons(
            confirm = "Continue",
            onConfirm = { close(onContinue) },
            dismiss = "Not now",
            onDismiss = { close(onDismiss) },
        )
    }
}
