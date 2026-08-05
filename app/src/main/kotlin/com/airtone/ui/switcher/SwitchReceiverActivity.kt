package com.airtone.ui.switcher

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.AirToneApplication
import com.airtone.model.Receiver
import com.airtone.ui.theme.AirToneTheme

/**
 * The speaker picker, opened from the "Switch" button on the notification.
 *
 * This exists because the system output switcher is not a workable home for
 * this. It only appears on a `MediaStyle` media card, which competes for
 * attention with whatever is actually playing and is hard to find, and it can
 * never appear in *another* app's picker — third-party routes are scoped to
 * their own session. A button on our own notification is one tap, always in the
 * same place, and says what it does.
 *
 * Launching from a notification action is also what makes this legal: a
 * foreground service may not start an activity by itself, but the tap on a
 * notification is a user action the platform accepts.
 */
class SwitchReceiverActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as AirToneApplication).container

        setContent {
            AirToneTheme {
                // Discovery runs only while this is collected, so opening the
                // dialog is what starts the scan and closing it stops it.
                val receivers by container.discovery.receivers
                    .collectAsStateWithLifecycle(initialValue = emptyList())
                val session by container.streaming.state.collectAsStateWithLifecycle()
                val active = session.activeReceiver

                AlertDialog(
                    onDismissRequest = ::finish,
                    confirmButton = {
                        TextButton(onClick = ::finish) { Text("Cancel") }
                    },
                    title = { Text("Switch speaker") },
                    text = {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            if (receivers.isEmpty()) {
                                Text(
                                    text = "Looking for receivers…",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            receivers.filter { it.capabilities.isSupported }.forEach { receiver ->
                                ReceiverRow(
                                    receiver = receiver,
                                    isActive = receiver.id == active?.id,
                                    onClick = {
                                        // Reuses the capture grant, so no
                                        // consent prompt and no interruption.
                                        container.streaming.switchTo(receiver)
                                        finish()
                                    },
                                )
                            }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun ReceiverRow(receiver: Receiver, isActive: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = !isActive, onClick = onClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(receiver.displayName, style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.size(2.dp))
            Text(
                text = receiver.capabilities.preferredCodec?.displayName.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (isActive) {
            Icon(
                imageVector = Icons.Default.Check,
                contentDescription = "Currently streaming here",
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}
