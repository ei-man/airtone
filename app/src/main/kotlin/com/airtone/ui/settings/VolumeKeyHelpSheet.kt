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

@Composable
internal fun VolumeKeyHelpSheet(mutePhone: Boolean, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val enabled = rememberOnResume { VolumeKeyInterception.isEnabled(context) }
    val canSetUp = VolumeKeyInterception.isSupported && !enabled

    AirToneSheet(onDismiss = onDismiss) { close ->
        SheetHeading(R.drawable.ic_line_vol, "Volume buttons")
        SheetLine(
            R.drawable.ic_line_check,
            "Use your phone's buttons to adjust speaker volume while streaming, even with the **screen off**.",
        )
        SheetLine(
            R.drawable.ic_line_vol,
            when {
                VolumeKeyInterception.isSupported && enabled ->
                    "The **AirTone volume keys** service is on. It sends button presses directly to AirTone."
                mutePhone ->
                    "**Mute phone while streaming** helps the buttons work in other apps. " +
                        "If another app takes over, open AirTone to adjust the volume."
                else ->
                    "If another app takes over the buttons, try turning on **Mute phone while streaming**."
            },
        )
        if (canSetUp) {
            SheetLine(
                R.drawable.ic_line_shield,
                "For more reliable control, enable **AirTone volume keys** under **Accessibility**. " +
                    "It never reads your screen.",
            )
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
