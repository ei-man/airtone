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
 * Explains the screen-capture consent before Android asks for it.
 *
 * The system dialog says *"AirTone will start capturing everything displayed
 * on your screen"*. For an app that only wants audio that is alarming, and
 * without this nothing tells the user why it is being asked — which makes
 * abandoning the app an entirely reasonable response.
 *
 * The reason is genuine and worth stating plainly: `MediaProjection` is the
 * only API Android offers for recording another app's audio. There is no
 * audio-only variant of the permission or of the dialog. AirTone reads the
 * audio stream and never the pixels.
 *
 * Shown until the user has been through it once, not every session. Android 14
 * requires fresh consent for *every* session, so the system dialog is
 * unavoidable each time; repeating a full explanation alongside it would just
 * become something to dismiss without reading.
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
