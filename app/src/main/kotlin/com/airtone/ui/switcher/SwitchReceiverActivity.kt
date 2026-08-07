package com.airtone.ui.switcher

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.AirToneApplication
import com.airtone.MainActivity
import com.airtone.R
import com.airtone.model.Receiver
import com.airtone.model.ReceiverKind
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

                    SwitchPanel(
                        instruction = if (active == null) {
                            "Tap a speaker to stream to it"
                        } else {
                            "Tap a speaker to move the audio there"
                        },
                        receivers = receivers.filter { it.capabilities.isSupported },
                        activeReceiverId = active?.id,
                        // Null with nothing playing, which is what keeps Stop
                        // off the panel on a cold press.
                        onStop = if (session.isActive) ::stopAndFinish else null,
                        onDismiss = ::finish,
                        onPick = { receiver ->
                            // Retargeting reuses the capture grant, so no
                            // consent prompt and no interruption. It fails only
                            // when there is no session to retarget.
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
        }
    }

    /**
     * Ends the session from the panel.
     *
     * A method rather than a lambda at the call site only so that passing it
     * conditionally stays readable there.
     */
    private fun stopAndFinish() {
        (application as AirToneApplication).container.streaming.stop()
        finish()
    }
}

/**
 * The picker, built to the shape of the panels the system's own Wi-Fi and
 * Bluetooth tiles open, because it is opened from the same place, over the same
 * shade, and does the same job: pick one thing off a list of nearby things.
 * Looking like anything else was the only reason it felt like it came from
 * somewhere else.
 *
 * That shape is specific, and every part of it below is copied deliberately: a
 * wide rounded sheet, a centred noun for a title with the instruction under it,
 * a short progress track, full-width rows carrying their own tinted background,
 * and a filled Done in the bottom corner.
 *
 * Built on a bare [Dialog] rather than `AlertDialog`, whose content padding is
 * fixed — rows that stop short of the sheet's edge cannot carry a background
 * that reads as a tap target, and that is most of the effect.
 * `usePlatformDefaultWidth` is off for the same reason: the platform's dialog
 * width is sized for a *message*, and this is a list of things to tap.
 */
@Composable
private fun SwitchPanel(
    instruction: String,
    receivers: List<Receiver>,
    activeReceiverId: String?,
    /** Null when there is no session, and then no Stop button is drawn. */
    onStop: (() -> Unit)?,
    onDismiss: () -> Unit,
    onPick: (Receiver) -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .widthIn(max = 420.dp),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(Modifier.padding(vertical = 24.dp)) {
                Text(
                    text = "Speakers",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = instruction,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                )
                Spacer(Modifier.height(16.dp))
                ScanTrack(scanning = receivers.isEmpty())
                Spacer(Modifier.height(16.dp))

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
                    // fill = false so a short list keeps the sheet short; the
                    // weight only matters once the list would outgrow the
                    // screen, and then it is what keeps Done reachable.
                    Column(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp),
                    ) {
                        receivers.forEach { receiver ->
                            ReceiverRow(
                                receiver = receiver,
                                isActive = receiver.id == activeReceiverId,
                                onClick = { onPick(receiver) },
                            )
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Outlined, so Done stays the filled one. Stop is the only
                    // thing on this panel that destroys something, and a
                    // destructive action should not also be the shape a thumb
                    // lands on by default — the same reason the system panels
                    // fill Done and outline what sits beside it.
                    if (onStop != null) {
                        OutlinedButton(onClick = onStop) { Text("Stop") }
                    }
                    Button(onClick = onDismiss) { Text("Done") }
                }
            }
        }
    }
}

/**
 * The short bar under the instruction, which the system panels use to say
 * whether they are still looking.
 *
 * It animates only until the first receiver arrives and is a flat rule after
 * that. Discovery genuinely never stops, so an indicator tied to *that* would
 * animate forever and start reading as "stuck" — the same reason the main
 * list has no progress bar across its top. Tying it to "have we found
 * anything yet" keeps it honest and keeps it brief.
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
                    // outlineVariant, not a surface tone: the surface roles
                    // either side of the sheet's own are a shade apart from it
                    // and the rule disappears.
                    .background(MaterialTheme.colorScheme.outlineVariant),
            )
        }
    }
}

/**
 * One speaker: a glyph and its name.
 *
 * Nothing else. The codec used to sit under the name and was the last of the
 * protocol detail left anywhere a normal user lands — the same argument that
 * emptied the subtitle in the main list, applied one screen later. What is
 * genuinely worth knowing at a glance is which kind of thing each one is, and
 * that is a glyph rather than a word.
 *
 * The active receiver is marked the way the system marks the connected network:
 * the whole row becomes a tinted pill and the glyph and name tint with it. That
 * replaces the tick that used to sit on the right, which said the same thing
 * again with a second icon. The tint changes lightness as well as hue, so it
 * survives without colour vision; [Icon]'s description is what carries it to a
 * screen reader, since no text says it any more.
 *
 * The glyph sits bare rather than in a tonal circle, which is the one thing the
 * system panels are firm about — a circle behind every icon turns a list of
 * rooms into a list of avatars.
 */
@Composable
private fun ReceiverRow(receiver: Receiver, isActive: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(28.dp))
            .background(if (isActive) colors.primaryContainer else Color.Transparent)
            .clickable(enabled = !isActive, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(receiver.kind.iconRes),
            contentDescription = if (isActive) "Currently streaming here" else null,
            tint = if (isActive) colors.onPrimaryContainer else colors.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
        Spacer(Modifier.width(16.dp))
        Text(
            text = receiver.displayName,
            style = MaterialTheme.typography.bodyLarge,
            color = if (isActive) colors.onPrimaryContainer else colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private val ReceiverKind.iconRes: Int
    get() = when (this) {
        ReceiverKind.SPEAKER -> R.drawable.ic_receiver_speaker
        ReceiverKind.TELEVISION -> R.drawable.ic_receiver_tv
        ReceiverKind.COMPUTER -> R.drawable.ic_receiver_laptop
        ReceiverKind.AV_RECEIVER -> R.drawable.ic_receiver_amplifier
    }
