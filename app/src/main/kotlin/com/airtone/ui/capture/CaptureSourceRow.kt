package com.airtone.ui.capture

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.AirToneApplication
import com.airtone.R
import com.airtone.capture.CaptureSource
import com.airtone.capture.InstalledApps
import com.airtone.ui.session.StreamingLaunch
import com.airtone.ui.theme.LocalLook
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * What is captured, as one button that opens the picker. [visible] is false
 * until the stored choice and its app's name have been read, so the button
 * never shows one source and then another.
 */
class CaptureSourceControls(
    val visible: Boolean,
    /** "All audio", or the chosen app's name. */
    val label: String,
    val isApp: Boolean,
    val onOpen: () -> Unit,
)

@Composable
fun captureSourceControls(launch: StreamingLaunch): CaptureSourceControls {
    val context = LocalContext.current
    val settings = (context.applicationContext as AirToneApplication).container.settings

    // Loaded while the button shows, so the picker opens with the list ready.
    LaunchedEffect(Unit) { InstalledApps.refresh(context) }

    val choice by settings.captureChoice.collectAsStateWithLifecycle(initialValue = null)
    val app = (choice?.source as? CaptureSource.App)?.packageName
    var appLabel by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(choice?.lastApp) {
        val lastApp = choice?.lastApp
        appLabel = lastApp?.let { withContext(Dispatchers.IO) { InstalledApps.labelOf(context, it) } }
        if (lastApp != null && appLabel == null) settings.forgetCaptureApp()
    }

    return CaptureSourceControls(
        visible = choice != null && (app == null || appLabel != null),
        label = if (app != null) appLabel.orEmpty() else CaptureSource.ALL_AUDIO_LABEL,
        isApp = app != null,
        onOpen = launch::chooseCaptureSource,
    )
}

@Composable
fun CaptureSourceRow(
    controls: CaptureSourceControls,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
) {
    if (!controls.visible) return
    val look = LocalLook.current
    val scheme = MaterialTheme.colorScheme

    Surface(
        onClick = controls.onOpen,
        shape = MaterialTheme.shapes.large,
        color = if (look.material) scheme.surfaceContainerHigh else look.card,
        border = look.cardEdge?.let { BorderStroke(1.dp, it) },
        modifier = modifier
            .fillMaxWidth()
            .padding(contentPadding)
            .testTag("capture_source")
            .semantics {
                role = Role.DropdownList
                contentDescription = "Streaming ${controls.label}. Change"
            },
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 10.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                painterResource(if (controls.isApp) R.drawable.ic_line_apps else R.drawable.ic_line_wave),
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
            Text(
                text = controls.label,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Icon(Icons.Filled.ArrowDropDown, contentDescription = null, tint = scheme.onSurfaceVariant)
        }
    }
}
