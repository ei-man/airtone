package com.airtone.ui.switcher

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.AirToneApplication
import com.airtone.MainActivity
import com.airtone.R
import com.airtone.model.Receiver
import com.airtone.ui.capture.CaptureSourceControls
import com.airtone.ui.capture.CaptureSourceRow
import com.airtone.ui.capture.captureSourceControls
import com.airtone.ui.permission.LocalNetworkPermission
import com.airtone.ui.session.StreamingLaunchHost
import com.airtone.ui.speakers.SessionErrorCard
import com.airtone.ui.speakers.SpeakerControls
import com.airtone.ui.speakers.SpeakerList
import com.airtone.ui.speakers.speakerControls
import com.airtone.ui.theme.AirToneTheme

/**
 * The speaker picker, opened from the notification's "Speakers" and from the
 * Quick Settings tile: both taps may launch an activity from the background.
 * The system output switcher can't host this (see `StreamingService`).
 *
 * With a session live a pick retargets it; with none it runs the full start
 * flow. The list is the app's own [SpeakerList].
 */
class SwitchReceiverActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as AirToneApplication).container

        // Without local network access, hand over to the app, whose explanation
        // is a full screen. Only a cold tile press gets here.
        if (!LocalNetworkPermission.isGranted(this)) {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            )
            finish()
            return
        }

        setContent {
            AirToneTheme(container.settings) {
                val receivers by container.discovery.receivers
                    .collectAsStateWithLifecycle(initialValue = emptyList())

                // Hidden, not finished, during a cold start: the consent flow
                // needs this activity for its dialogs.
                var picking by remember { mutableStateOf(true) }

                // With one speaker on the network, switching it on ends the visit.
                fun settled() {
                    if (receivers.size <= 1) finish() else picking = true
                }

                StreamingLaunchHost(onStarted = ::settled, onCancelled = ::settled) { launch ->
                    val controls = speakerControls(
                        launch = launch,
                        onPlay = { receiver ->
                            picking = false
                            launch.play(receiver)
                        },
                    )

                    val capture = captureSourceControls(launch, streaming = controls.session.isActive)

                    if (picking) {
                        SwitchPanel(
                            receivers = receivers,
                            controls = controls,
                            capture = capture,
                            onDismiss = ::finish,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Shaped like the panels the system's Wi-Fi and Bluetooth tiles open, around
 * the app's own list.
 *
 * A bare [Dialog], not `AlertDialog`, whose fixed padding would inset the
 * cards; the platform's default width is sized for a message, not a list.
 */
@Composable
private fun SwitchPanel(
    receivers: List<Receiver>,
    controls: SpeakerControls,
    capture: CaptureSourceControls,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        SwitchPanelContent(receivers, controls, capture, onDismiss)
    }
}

/** The sheet outside its window, which previews and render tests can't reach. */
@Composable
internal fun SwitchPanelContent(
    receivers: List<Receiver>,
    controls: SpeakerControls,
    capture: CaptureSourceControls,
    onDismiss: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            // Vertical too, so a long list still reads as a sheet.
            .padding(horizontal = 16.dp, vertical = 24.dp)
            .widthIn(max = 420.dp),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(Modifier.padding(vertical = 24.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GlowingMark()
                Spacer(Modifier.width(10.dp))
                Text(
                    text = "AirTone",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Spacer(Modifier.height(16.dp))
            if (!capture.locked) {
                CaptureSourceRow(capture, Modifier.padding(start = 8.dp, end = 8.dp, bottom = 12.dp))
            }
            SessionErrorCard(
                session = controls.session,
                onDismiss = controls.onDismissError,
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
            )
            ScanTrack(scanning = receivers.isEmpty())

            if (receivers.isEmpty()) {
                Text(
                    text = "Looking for speakers…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 20.dp),
                )
            } else {
                // Short lists keep the sheet short; long ones keep Done reachable.
                SpeakerList(
                    receivers = receivers,
                    controls = controls,
                    modifier = Modifier.weight(1f, fill = false),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                )
            }

            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(onClick = onDismiss) { Text("Done") }
            }
        }
    }
}

@Composable
private fun GlowingMark() {
    val accent = MaterialTheme.colorScheme.primary
    Icon(
        painter = painterResource(R.drawable.ic_mark),
        contentDescription = null,
        tint = accent,
        modifier = Modifier
            .size(28.dp)
            .drawBehind {
                drawCircle(
                    Brush.radialGradient(listOf(accent.copy(alpha = 0.35f), Color.Transparent), radius = size.minDimension),
                    radius = size.minDimension,
                )
            },
    )
}

/**
 * Animates until the first receiver arrives. Discovery never stops, so tied to
 * that it would animate forever and read as stuck.
 */
@Composable
private fun ScanTrack(scanning: Boolean) {
    val shape = RoundedCornerShape(percent = 50)
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        if (scanning) {
            LinearProgressIndicator(modifier = Modifier.width(120.dp).clip(shape))
        } else {
            Box(
                Modifier
                    .width(120.dp)
                    .height(4.dp)
                    .clip(shape)
                    // A surface tone would vanish against the sheet.
                    .background(MaterialTheme.colorScheme.outlineVariant),
            )
        }
    }
}
