package com.airtone.ui.settings

import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.AirToneApplication
import com.airtone.capture.ConsentShortcut
import com.airtone.model.AirPlayVersion
import com.airtone.model.AudioCodec
import com.airtone.model.BufferDepth
import com.airtone.model.ReconnectWindow
import com.airtone.ui.switcher.SwitchTileService
import com.airtone.ui.switcher.TileAddedDialog
import com.airtone.ui.theme.ThemeColor
import com.airtone.ui.theme.swatch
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
    val airPlayVersion by settings.airPlayVersion
        .collectAsStateWithLifecycle(initialValue = AirPlayVersion.AUTOMATIC)
    val bufferDepth by settings.bufferDepth
        .collectAsStateWithLifecycle(initialValue = BufferDepth.AUTOMATIC)
    val adaptiveWifi by settings.adaptiveWifiLock.collectAsStateWithLifecycle(initialValue = true)
    val reconnectWindow by settings.reconnectWindow
        .collectAsStateWithLifecycle(initialValue = ReconnectWindow.DEFAULT)
    var editingReconnectWindow by remember { mutableStateOf(false) }
    val showTechnicalDetails by settings.showTechnicalDetails
        .collectAsStateWithLifecycle(initialValue = false)
    val themeColor by settings.themeColor
        .collectAsStateWithLifecycle(initialValue = ThemeColor.DEFAULT)
    var tileAdded by remember { mutableStateOf(false) }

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
            Text(
                text = "Colour",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 8.dp),
            )
            ColourPicker(
                current = themeColor,
                onSelect = { colour -> scope.launch { settings.setThemeColor(colour) } },
            )

            HorizontalDivider(Modifier.padding(top = 16.dp))

            SwitchRow(
                title = "Mute this phone while streaming",
                description = "Stops the same audio coming out of the phone as well " +
                    "as the speaker. The phone's volume is put back when you stop.",
                tag = "setting_mute_phone",
                checked = silenceThisPhone,
                onCheckedChange = { enabled ->
                    scope.launch { settings.setSilenceThisPhone(enabled) }
                },
            )

            HorizontalDivider()

            ActionRow(
                title = "Add the speaker tile to Quick Settings",
                description = "Stream to your speakers with 2 taps without even " +
                    "opening the app",
                tag = "setting_add_tile",
                onClick = { SwitchTileService.requestAdd(context) { tileAdded = true } },
            )

            if (tileAdded) TileAddedDialog(onDismiss = { tileAdded = false })

            HorizontalDivider()

            if (ConsentShortcut.isSupported) {
                ConsentShortcutRow()

                HorizontalDivider()
            }

            Text(
                text = "Keep trying to reconnect for",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
            )
            Text(
                text = "How long a speaker that drops off — the Wi-Fi goes away, say " +
                    "— is retried before AirTone gives up on it. Any other speakers " +
                    "carry on meanwhile. Waiting keeps the stream ready to resume, " +
                    "which costs some battery.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            ReconnectWindow.PRESETS.forEach { window ->
                ChoiceRow(
                    window.label,
                    tag = "reconnect_${window.seconds ?: "until_stopped"}",
                    selected = reconnectWindow == window,
                ) {
                    scope.launch { settings.setReconnectWindow(window) }
                }
            }
            val custom = reconnectWindow !in ReconnectWindow.PRESETS
            ChoiceRow(
                "Custom",
                tag = "reconnect_custom",
                selected = custom,
                description = if (custom) reconnectWindow.label else "Minutes and seconds of your own",
            ) {
                editingReconnectWindow = true
            }
            if (editingReconnectWindow) {
                ReconnectWindowDialog(
                    current = reconnectWindow,
                    onConfirm = { window ->
                        editingReconnectWindow = false
                        scope.launch { settings.setReconnectWindow(window) }
                    },
                    onDismiss = { editingReconnectWindow = false },
                )
            }

            HorizontalDivider(Modifier.padding(top = 8.dp))

            SwitchRow(
                title = "Advanced mode",
                description = "Shows technical details and unlocks advanced settings " +
                    "as well. None of it is needed for streaming to the speakers",
                tag = "setting_technical_details",
                checked = showTechnicalDetails,
                onCheckedChange = { enabled ->
                    scope.launch { settings.setShowTechnicalDetails(enabled) }
                },
            )

            // Everything past here is diagnostic. It is gated rather than
            // deleted: this protocol cannot be debugged without it, and the
            // codec override in particular exists because a receiver's
            // advertised formats are a claim and not a promise.
            if (!showTechnicalDetails) return@Column

            HorizontalDivider()

            Text(
                text = "AirPlay version",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
            )
            Text(
                text = "Automatic uses AirPlay 2 where a speaker offers it, which keeps " +
                    "volume control working for the whole stream, and falls back to " +
                    "AirPlay 1 for a speaker that will not take it. A speaker that fell " +
                    "back is remembered until this is changed.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            ChoiceRow("Automatic", tag = "airplay_automatic", airPlayVersion == AirPlayVersion.AUTOMATIC) {
                scope.launch { settings.setAirPlayVersion(AirPlayVersion.AUTOMATIC) }
            }
            ChoiceRow("Always AirPlay 2", tag = "airplay_2", airPlayVersion == AirPlayVersion.AIRPLAY_2) {
                scope.launch { settings.setAirPlayVersion(AirPlayVersion.AIRPLAY_2) }
            }
            ChoiceRow("Always AirPlay 1", tag = "airplay_1", airPlayVersion == AirPlayVersion.AIRPLAY_1) {
                scope.launch { settings.setAirPlayVersion(AirPlayVersion.AIRPLAY_1) }
            }

            HorizontalDivider(Modifier.padding(top = 8.dp))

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
            ChoiceRow("Automatic", tag = "codec_automatic", codecOverride == null) {
                scope.launch { settings.setCodecOverride(null) }
            }
            ChoiceRow("Always ALAC", tag = "codec_alac", codecOverride == AudioCodec.ALAC) {
                scope.launch { settings.setCodecOverride(AudioCodec.ALAC) }
            }
            ChoiceRow("Always PCM", tag = "codec_pcm", codecOverride == AudioCodec.PCM) {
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
                text = "How far ahead of the speaker the audio runs. Deeper survives " +
                    "a worse network; shallower makes stopping and volume changes " +
                    "feel more immediate. Speakers rarely say how much they can " +
                    "hold, so Automatic uses two seconds — which both of the " +
                    "speakers this was built against accept. If one goes silent " +
                    "after raising this, it could not hold that much; drop back down.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            BufferDepth.entries.forEach { depth ->
                // From the enum name, not the label: "2 seconds" is prose and
                // may be reworded, `AUTOMATIC` is the thing itself.
                ChoiceRow(
                    depth.label,
                    tag = "buffer_${depth.name.lowercase()}",
                    selected = bufferDepth == depth,
                ) {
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
                tag = "setting_wifi_priority",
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
                tag = "setting_export_log",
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

/**
 * A row of colour swatches.
 *
 * Swatches rather than a list of names, because the thing being chosen is the
 * colour itself — a radio list would make you pick "Teal" and then find out
 * what that meant. The selected one is marked with a tick in its own
 * contrasting colour, which is also the only way this stays usable for anyone
 * who cannot tell two of the hues apart.
 */
@Composable
private fun ColourPicker(current: ThemeColor, onSelect: (ThemeColor) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ThemeColor.entries.forEach { colour ->
            val swatch = colour.swatch()
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.width(64.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(swatch)
                        .border(
                            width = if (colour == current) 3.dp else 1.dp,
                            color = if (colour == current) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.outlineVariant
                            },
                            shape = CircleShape,
                        )
                        .clickable(onClickLabel = colour.label) { onSelect(colour) }
                        // Qualified: the bare name resolves to this function's
                        // own parameter, not the semantics property.
                        .semantics { this.selected = colour == current },
                    contentAlignment = Alignment.Center,
                ) {
                    if (colour == current) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = null,
                            tint = contentColorOn(swatch),
                        )
                    }
                }
                Spacer(Modifier.size(4.dp))
                Text(
                    text = colour.label,
                    style = MaterialTheme.typography.labelSmall,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Black or white, whichever the tick will actually be visible in.
 *
 * The swatches span light amber to deep indigo, and the wallpaper one can be
 * anything at all, so a fixed tick colour disappears on some of them.
 * Luminance is the sRGB relative-luminance formula; 0.5 is about where a mid
 * grey stops reading as dark.
 */
private fun contentColorOn(background: Color): Color =
    if (background.luminance() > 0.5f) Color.Black else Color.White

/** [tag] goes on the radio for the same reason it goes on the switch above. */
@Composable
private fun ChoiceRow(
    label: String,
    tag: String,
    selected: Boolean,
    description: String? = null,
    onSelect: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected = selected, onClick = onSelect, modifier = Modifier.testTag(tag))
        Column {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (description != null) {
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun ActionRow(title: String, description: String, tag: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(tag)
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

/**
 * [tag] lands on the switch and not on the row, even though both toggle the
 * setting. The switch is the node that carries `checked` into the accessibility
 * tree, so tagging it makes one query answer both "where do I tap this" and
 * "what is it set to now"; a tag on the row answers only the first.
 */
@Composable
private fun SwitchRow(
    title: String,
    description: String,
    tag: String,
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
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(tag),
        )
    }
}
