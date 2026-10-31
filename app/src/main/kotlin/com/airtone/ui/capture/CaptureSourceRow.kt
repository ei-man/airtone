package com.airtone.ui.capture

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.AirToneApplication
import com.airtone.capture.CaptureSource
import com.airtone.capture.ConsentShortcutState
import com.airtone.capture.InstalledApps
import com.airtone.ui.RefreshOnResume
import com.airtone.ui.session.StreamingLaunch
import com.airtone.ui.theme.LocalLook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * [visible] is false until the stored choice has been read, so "Choose app"
 * never flashes before a remembered app arrives.
 *
 * [asksConsent] is false where the consent shortcut is active, so the info
 * dialog does not explain a system dialog that will never appear.
 *
 * [locked] is a running session: the capture is scoped when the projection is
 * acquired and Android will not re-scope one.
 */
class CaptureSourceControls(
    val visible: Boolean,
    val asksConsent: Boolean,
    val selected: CaptureSource?,
    val lastAppPackage: String?,
    val lastAppLabel: String?,
    val locked: Boolean,
    val onSelect: (CaptureSource) -> Unit,
    val onChooseApp: () -> Unit,
)

@Composable
fun captureSourceControls(launch: StreamingLaunch, streaming: Boolean): CaptureSourceControls {
    val context = LocalContext.current
    val settings = (context.applicationContext as AirToneApplication).container.settings
    val scope = rememberCoroutineScope()

    val choice by settings.captureChoice.collectAsStateWithLifecycle(initialValue = null)
    val lastApp = choice?.lastApp
    var label by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(lastApp) {
        label = lastApp?.let { withContext(Dispatchers.IO) { InstalledApps.labelOf(context, it) } }
        if (lastApp != null && label == null) settings.forgetCaptureApp()
    }

    RefreshOnResume { ConsentShortcutState.refresh(context) }
    val consentAllowed by ConsentShortcutState.allowed.collectAsStateWithLifecycle()

    return CaptureSourceControls(
        visible = choice != null,
        asksConsent = !consentAllowed,
        selected = choice?.source,
        lastAppPackage = lastApp,
        lastAppLabel = label,
        locked = streaming,
        onSelect = { source -> scope.launch { settings.setCaptureSource(source) } },
        onChooseApp = launch::chooseCaptureApp,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CaptureSourceRow(controls: CaptureSourceControls, modifier: Modifier = Modifier) {
    if (!controls.visible) return

    val appLabel = controls.lastAppLabel
    val appPackage = controls.lastAppPackage
    val hasApp = appLabel != null && appPackage != null
    val count = if (hasApp) 3 else 2

    var explain by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val look = LocalLook.current
    val colors = if (look.material) {
        SegmentedButtonDefaults.colors(
            activeContainerColor = look.segment,
            activeContentColor = look.onSegment,
        )
    } else {
        SegmentedButtonDefaults.colors(
            activeContainerColor = look.segment,
            activeContentColor = look.onSegment,
            activeBorderColor = Color.Transparent,
            inactiveContainerColor = look.card,
            inactiveContentColor = scheme.onSurfaceVariant,
            inactiveBorderColor = Color.Transparent,
            disabledActiveContainerColor = look.segment.copy(alpha = look.segment.alpha * 0.5f),
            disabledActiveContentColor = look.onSegment.copy(alpha = 0.6f),
            disabledActiveBorderColor = Color.Transparent,
            disabledInactiveContainerColor = look.card.copy(alpha = look.card.alpha * 0.6f),
            disabledInactiveContentColor = scheme.onSurfaceVariant.copy(alpha = 0.6f),
            disabledInactiveBorderColor = Color.Transparent,
        )
    }

    Column(modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)) {
        if (controls.locked) {
            Text(
                text = "Stop streaming to choose another audio source.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            SingleChoiceSegmentedButtonRow(
                modifier = Modifier.weight(1f).testTag("capture_source"),
            ) {
                SegmentedButton(
                    selected = controls.selected is CaptureSource.SystemAudio,
                    onClick = { controls.onSelect(CaptureSource.SystemAudio) },
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = count),
                    enabled = !controls.locked,
                    colors = colors,
                    icon = {},
                    label = { SegmentLabel("All audio") },
                )
                SegmentedButton(
                    selected = controls.selected == null,
                    onClick = controls.onChooseApp,
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = count),
                    enabled = !controls.locked,
                    colors = colors,
                    icon = {},
                    label = { SegmentLabel("Choose app") },
                )
                if (hasApp) {
                    SegmentedButton(
                        selected = (controls.selected as? CaptureSource.App)?.packageName == appPackage,
                        onClick = { controls.onSelect(CaptureSource.App(appPackage)) },
                        shape = SegmentedButtonDefaults.itemShape(index = 2, count = count),
                        enabled = !controls.locked,
                        colors = colors,
                        icon = {},
                        label = { SegmentLabel(appLabel) },
                    )
                }
            }
            IconButton(
                onClick = { explain = true },
                modifier = Modifier.testTag("explain_capture_source"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = "What gets streamed",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (explain) CaptureSourceDialog(asksConsent = controls.asksConsent, onDismiss = { explain = false })
}

/** Matched by its button label: a `testTag` does not reach into a Dialog's own window. */
@Composable
private fun CaptureSourceDialog(asksConsent: Boolean, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("Got it") } },
        title = { Text("What gets streamed") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Choose what plays on your speakers: everything your phone " +
                        "plays (All audio), or the sound of one app.",
                )
                if (asksConsent) {
                    Text(
                        "Android has no permission for recording sound alone, so " +
                            "AirTone has to use the screen-sharing one. That's why, " +
                            "when you start, Android asks whether to share one app " +
                            "or your entire screen. The question is only about the " +
                            "picture on your screen, which AirTone never looks at.",
                    )
                    Text(
                        "So pick any app there — it changes nothing. The sound " +
                            "always comes from what you chose here.",
                    )
                }
                Text(
                    "A few apps don't allow their sound to be recorded. Those stay " +
                        "silent on the speaker whichever option you pick.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
}

@Composable
private fun SegmentLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}
