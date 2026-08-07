package com.airtone.ui.switcher

import android.content.Intent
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.AirToneApplication
import com.airtone.MainActivity
import com.airtone.model.Receiver
import com.airtone.ui.permission.LocalNetworkPermission
import com.airtone.ui.session.StreamingLaunchHost
import com.airtone.ui.theme.AirToneTheme
import com.airtone.ui.theme.ThemeColor

/**
 * The speaker picker, opened from the "Switch" button on the notification and
 * from the Quick Settings tile.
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
 * notification is a user action the platform accepts. A tile click carries the
 * same permission, which is what lets [SwitchTileService] reuse this screen.
 *
 * Picking a receiver while a session is live retargets it, reusing the capture
 * grant. With nothing streaming there is no grant to reuse, so the pick runs
 * the full start flow instead — consent and all — and this is then the only
 * screen the user ever sees.
 */
class SwitchReceiverActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as AirToneApplication).container

        // Without local network access nothing can be connected to, and the
        // explanation for it is a full screen that has no business appearing as
        // a dialog over someone's home screen. Hand the whole thing to the app.
        // Only reachable from a cold tile press: a live session proves the
        // grant, and the notification only exists while one is running.
        if (!LocalNetworkPermission.isGranted(this)) {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            )
            finish()
            return
        }

        setContent {
            val themeColor by container.settings.themeColor
                .collectAsStateWithLifecycle(initialValue = ThemeColor.DEFAULT)
            AirToneTheme(themeColor = themeColor) {
                StreamingLaunchHost(onStarted = ::finish, onCancelled = ::finish) { launch ->
                    // Discovery runs only while this is collected, so opening the
                    // dialog is what starts the scan and closing it stops it.
                    val receivers by container.discovery.receivers
                        .collectAsStateWithLifecycle(initialValue = emptyList())
                    val session by container.streaming.state.collectAsStateWithLifecycle()
                    val active = session.activeReceiver

                    // Hidden rather than finished once a cold start begins: the
                    // consent flow needs this activity alive to host it, but the
                    // list underneath it has already served its purpose.
                    var picking by remember { mutableStateOf(true) }
                    if (!picking) return@StreamingLaunchHost

                    AlertDialog(
                        onDismissRequest = ::finish,
                        confirmButton = {
                            TextButton(onClick = ::finish) { Text("Cancel") }
                        },
                        title = { Text(if (active == null) "Stream to" else "Switch speaker") },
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
                                            // Retargeting reuses the capture
                                            // grant, so no consent prompt and no
                                            // interruption. It fails only when
                                            // there is no session to retarget.
                                            if (container.streaming.switchTo(receiver)) {
                                                finish()
                                            } else {
                                                picking = false
                                                launch.begin(receiver)
                                            }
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
