package com.airtone.ui.capture

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * [visible] is false where Android still asks for consent on every start — a
 * second question stacked in front of that dialog earns less than its space,
 * and `StreamingLaunchHost` resolves the same predicate to the system mix so a
 * remembered app is never sent from a control that is not drawn — and until
 * the stored choice has been read, so "Choose app" never flashes before a
 * remembered app arrives.
 *
 * [locked] is a running session: the capture is scoped when the projection is
 * acquired and Android will not re-scope one.
 */
class CaptureSourceControls(
    val visible: Boolean,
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
        visible = consentAllowed && choice != null,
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

    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier.fillMaxWidth().testTag("capture_source"),
        ) {
            SegmentedButton(
                selected = controls.selected is CaptureSource.SystemAudio,
                onClick = { controls.onSelect(CaptureSource.SystemAudio) },
                shape = SegmentedButtonDefaults.itemShape(index = 0, count = count),
                enabled = !controls.locked,
                icon = {},
                label = { SegmentLabel("System audio") },
            )
            SegmentedButton(
                selected = controls.selected == null,
                onClick = controls.onChooseApp,
                shape = SegmentedButtonDefaults.itemShape(index = 1, count = count),
                enabled = !controls.locked,
                icon = {},
                label = { SegmentLabel("Choose app") },
            )
            if (hasApp) {
                SegmentedButton(
                    selected = (controls.selected as? CaptureSource.App)?.packageName == appPackage,
                    onClick = { controls.onSelect(CaptureSource.App(appPackage)) },
                    shape = SegmentedButtonDefaults.itemShape(index = 2, count = count),
                    enabled = !controls.locked,
                    icon = {},
                    label = { SegmentLabel(appLabel) },
                )
            }
        }

        if (controls.locked) {
            Text(
                text = "Stop streaming to send something else.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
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
