package com.airtone.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.airtone.ui.rememberOnResume
import com.airtone.volumekeys.VolumeKeyInterception

/**
 * Why the volume buttons sometimes miss the speaker, worded per flavour: `play`
 * has no key filter to grant.
 */
@Composable
internal fun VolumeKeyHelpDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val enabled = rememberOnResume { VolumeKeyInterception.isEnabled(context) }
    val everywhere = VolumeKeyInterception.isSupported && enabled
    val canSetUp = VolumeKeyInterception.isSupported && !enabled

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Volume buttons") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    if (everywhere) {
                        "AirTone's volume key service is switched on, so the " +
                            "buttons reach the speaker from any app."
                    } else {
                        "The buttons reach the speaker while AirTone is on " +
                            "screen, and from the home screen and the lock screen."
                    },
                )
                Text(
                    when {
                        everywhere ->
                            "If they stop working, check the service is still " +
                                "switched on under Accessibility in your phone's " +
                                "settings — Android turns services off after an " +
                                "update or a restore."

                        canSetUp ->
                            "While another app is in the foreground, Android " +
                                "hands the volume buttons to that app instead. " +
                                "AirTone can take them back, but it needs " +
                                "accessibility permission to see the presses. It " +
                                "reads nothing on your screen and does nothing " +
                                "else with it."

                        else ->
                            "While another app is in the foreground, Android " +
                                "hands the volume buttons to that app instead, " +
                                "and the only way to take them back is a service " +
                                "Google Play allows in accessibility apps alone. " +
                                "This build therefore does not contain one. The " +
                                "version of AirTone distributed outside Google " +
                                "Play does."
                    },
                )
            }
        },
        confirmButton = {
            if (canSetUp) {
                TextButton(
                    onClick = {
                        VolumeKeyInterception.settingsIntent()?.let(context::startActivity)
                        onDismiss()
                    },
                ) { Text("Open settings") }
            } else {
                TextButton(onClick = onDismiss) { Text("Got it") }
            }
        },
        dismissButton = if (canSetUp) {
            { TextButton(onClick = onDismiss) { Text("Not now") } }
        } else {
            null
        },
    )
}
