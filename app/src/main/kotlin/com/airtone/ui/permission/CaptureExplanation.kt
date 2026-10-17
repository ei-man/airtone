package com.airtone.ui.permission

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

/**
 * Explains, once, why Android's consent dialog says AirTone will capture the
 * screen: `MediaProjection` is the only way to record another app's audio, and
 * it has no audio-only variant.
 */
@Composable
fun CaptureExplanationDialog(
    receiverName: String,
    onContinue: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Android will ask about your screen") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "To play this phone's audio on $receiverName, AirTone has to " +
                        "record what your other apps are playing.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "Android offers only one way to do that, and it is the same " +
                        "permission used for screen recording — so the next dialog will " +
                        "talk about capturing your screen.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "AirTone uses the audio and nothing else. It never reads, " +
                        "records or sends what is on your screen.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "Android asks again every time you start playing. That is a " +
                        "rule of the system, not a choice AirTone makes.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = onContinue) { Text("Continue") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Not now") } },
    )
}
