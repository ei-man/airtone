package com.airtone.ui.settings

import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.AirToneApplication
import com.airtone.model.AudioCodec
import com.airtone.model.BufferDepth
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Settings: local silencing, codec override, buffer depth, the Wi-Fi policy and
 * log export.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as AirToneApplication).container
    val settings = container.settings
    val protocolLog = container.protocolLog
    val scope = rememberCoroutineScope()

    val silenceThisPhone by settings.silenceThisPhone.collectAsStateWithLifecycle(initialValue = true)
    val codecOverride by settings.codecOverride.collectAsStateWithLifecycle(initialValue = null)
    val bufferDepth by settings.bufferDepth
        .collectAsStateWithLifecycle(initialValue = BufferDepth.AUTOMATIC)
    val adaptiveWifi by settings.adaptiveWifiLock.collectAsStateWithLifecycle(initialValue = true)

    // The user picks the destination, so the log leaves the app only where they
    // put it. Copying happens off the main thread: this reads megabytes of file.
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { protocolLog.writeTo(it) }
            }.onFailure { Log.w("AirTone", "log export failed", it) }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { insets ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(insets)
                .verticalScroll(rememberScrollState()),
        ) {
            SwitchRow(
                title = "Silence this phone while streaming",
                description = "Mutes the phone's own music output so the audio " +
                    "is only heard from the receiver. It does not affect what is " +
                    "sent, and the phone's volume is restored when streaming stops.",
                checked = silenceThisPhone,
                onCheckedChange = { enabled ->
                    scope.launch { settings.setSilenceThisPhone(enabled) }
                },
            )

            HorizontalDivider()

            Text(
                text = "Audio format",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
            )
            Text(
                text = "Automatic prefers ALAC. What a receiver advertises and " +
                    "what it will actually play are different questions — the " +
                    "target hardware advertises PCM and then plays silence — so " +
                    "these are for testing a format deliberately.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            ChoiceRow("Automatic", codecOverride == null) {
                scope.launch { settings.setCodecOverride(null) }
            }
            ChoiceRow("Always ALAC", codecOverride == AudioCodec.ALAC) {
                scope.launch { settings.setCodecOverride(AudioCodec.ALAC) }
            }
            ChoiceRow("Always PCM", codecOverride == AudioCodec.PCM) {
                scope.launch { settings.setCodecOverride(AudioCodec.PCM) }
            }

            HorizontalDivider(Modifier.padding(top = 8.dp))

            Text(
                text = "Buffer depth",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
            )
            Text(
                text = "How far ahead of the speaker the audio runs. Deeper gives a " +
                    "lost packet more time to be resent before the gap is heard; " +
                    "shallower makes stopping and volume changes feel more immediate. " +
                    "Receivers rarely say how much they can hold — both of the ones " +
                    "this was built against say nothing — so Automatic uses a safe " +
                    "250 ms and a deeper setting is worth trying rather than assuming. " +
                    "If a receiver goes silent after raising this, it could not hold " +
                    "that much; drop back down.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            BufferDepth.entries.forEach { depth ->
                ChoiceRow(depth.label, bufferDepth == depth) {
                    scope.launch { settings.setBufferDepth(depth) }
                }
            }

            HorizontalDivider(Modifier.padding(top = 8.dp))

            SwitchRow(
                title = "Raise Wi-Fi priority when the link struggles",
                description = "Takes the Wi-Fi radio out of power save while packets " +
                    "are being lost, and lets it go back afterwards. Costs battery " +
                    "only while it is engaged. Android only honours it with the " +
                    "screen on and AirTone in the foreground.",
                checked = adaptiveWifi,
                onCheckedChange = { enabled ->
                    scope.launch { settings.setAdaptiveWifiLock(enabled) }
                },
            )

            HorizontalDivider()

            ActionRow(
                title = "Export protocol log",
                description = "${protocolLog.sizeBytes / 1024} KB recorded. Handshake, " +
                    "timing and audio events with millisecond timing, enough to " +
                    "reconstruct a dropout. Credentials are redacted.",
                onClick = { exportLauncher.launch(exportFileName()) },
            )
        }
    }
}

/** Distinct per export, so repeated exports do not overwrite each other. */
private fun exportFileName(): String {
    val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
        .withZone(ZoneId.systemDefault())
        .format(Instant.now())
    return "airtone-log-$stamp.txt"
}

@Composable
private fun ChoiceRow(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun ActionRow(title: String, description: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.size(2.dp))
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.size(2.dp))
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
