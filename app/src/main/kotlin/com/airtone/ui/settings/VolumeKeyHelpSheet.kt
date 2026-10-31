package com.airtone.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.airtone.R
import com.airtone.ui.AirToneSheet
import com.airtone.ui.SheetButtons
import com.airtone.ui.SheetHeading
import com.airtone.ui.SheetLine
import com.airtone.ui.rememberOnResume
import com.airtone.volumekeys.VolumeKeyInterception

/**
 * Why the volume buttons sometimes miss the speaker, worded per flavour: `play`
 * has no key filter to grant.
 */
@Composable
internal fun VolumeKeyHelpSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val enabled = rememberOnResume { VolumeKeyInterception.isEnabled(context) }
    val everywhere = VolumeKeyInterception.isSupported && enabled
    val canSetUp = VolumeKeyInterception.isSupported && !enabled

    AirToneSheet(onDismiss = onDismiss) { close ->
        SheetHeading(R.drawable.ic_line_vol, "Volume buttons")
        if (everywhere) {
            SheetLine(
                R.drawable.ic_line_check,
                "AirTone's volume key service is on, so the buttons reach the speaker **from any app**.",
            )
            SheetLine(
                R.drawable.ic_line_shield,
                "If they stop working, check the service is still on under **Accessibility** in " +
                    "your phone's settings. Android turns services off after an update or a restore.",
            )
        } else {
            SheetLine(
                R.drawable.ic_line_check,
                "They control the speakers while AirTone is open, and from the **home and lock screens**.",
            )
            SheetLine(
                R.drawable.ic_line_vol,
                "In another app, Android gives the buttons to **that app** instead.",
            )
            SheetLine(
                R.drawable.ic_line_shield,
                if (canSetUp) {
                    "AirTone can take them back with **accessibility permission**. It only sees " +
                        "the presses, nothing on your screen."
                } else {
                    "Taking them back needs a service Google Play only allows in accessibility " +
                        "apps, so this build leaves it out. **The version of AirTone from outside " +
                        "Google Play** has it."
                },
            )
        }
        if (canSetUp) {
            SheetButtons(
                confirm = "Open settings",
                onConfirm = {
                    close {
                        VolumeKeyInterception.settingsIntent()?.let(context::startActivity)
                        onDismiss()
                    }
                },
                dismiss = "Not now",
                onDismiss = { close(onDismiss) },
            )
        } else {
            SheetButtons(confirm = "Got it", onConfirm = { close(onDismiss) })
        }
    }
}
