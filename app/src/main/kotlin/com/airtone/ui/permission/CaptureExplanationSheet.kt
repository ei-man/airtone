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
            "To play on **$receiverName**, AirTone takes the sound your other apps are playing.",
        )
        SheetLine(
            R.drawable.ic_line_screen,
            "Android only offers that through its **screen recording** permission, so its " +
                "next window talks about your screen.",
        )
        SheetLine(
            R.drawable.ic_line_shield,
            "AirTone uses the audio and nothing else. It **never reads, records or sends** your screen.",
        )
        SheetNote("Android asks again each time you start playing. That's its rule, not AirTone's.")
        SheetButtons(
            confirm = "Continue",
            onConfirm = { close(onContinue) },
            dismiss = "Not now",
            onDismiss = { close(onDismiss) },
        )
    }
}
