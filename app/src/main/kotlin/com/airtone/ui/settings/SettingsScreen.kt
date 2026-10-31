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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.AirToneApplication
import com.airtone.capture.ConsentShortcut
import com.airtone.model.AirPlayVersion
import com.airtone.model.BufferDepth
import com.airtone.model.ReconnectWindow
import com.airtone.ui.switcher.SwitchTileService
import com.airtone.ui.switcher.TileAddedDialog
import com.airtone.ui.theme.AppTheme
import com.airtone.ui.theme.Appearance
import com.airtone.ui.theme.LocalLook
import com.airtone.ui.theme.look
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit, onLicences: () -> Unit, onPrivacy: () -> Unit) {
    val context = LocalContext.current
    val container = (context.applicationContext as AirToneApplication).container
    val settings = container.settings
    val protocolLog = container.protocolLog
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current

    val silenceThisPhone by settings.silenceThisPhone.collectAsStateWithLifecycle(initialValue = true)
    val airPlayVersion by settings.airPlayVersion
        .collectAsStateWithLifecycle(initialValue = AirPlayVersion.AUTOMATIC)
    val bufferDepth by settings.bufferDepth
        .collectAsStateWithLifecycle(initialValue = BufferDepth.DEFAULT)
    val reconnectWindow by settings.reconnectWindow
        .collectAsStateWithLifecycle(initialValue = ReconnectWindow.DEFAULT)
    var editingReconnectWindow by remember { mutableStateOf(false) }
    val showTechnicalDetails by settings.showTechnicalDetails
        .collectAsStateWithLifecycle(initialValue = false)
    val theme by settings.theme.collectAsStateWithLifecycle(initialValue = AppTheme.DEFAULT)
    val appearance by settings.appearance.collectAsStateWithLifecycle(initialValue = Appearance.DEFAULT)
    var tileAdded by remember { mutableStateOf(false) }
    var explainingVolumeKeys by remember { mutableStateOf(false) }

    // Off the main thread: megabytes of file.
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
                text = "Theme",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 8.dp),
            )
            ThemePicker(
                current = theme,
                dark = LocalLook.current.dark,
                onSelect = { scope.launch { settings.setTheme(it) } },
            )
            ChoiceDropdown(
                title = "Light or dark",
                tag = "setting_appearance",
                current = appearance,
                options = Appearance.entries,
                label = { it.label },
                onSelect = { scope.launch { settings.setAppearance(it) } },
            )

            HorizontalDivider(Modifier.padding(top = 8.dp))

            SwitchRow(
                title = "Mute this phone while streaming",
                description = "So the sound only comes from the speakers. Your phone's " +
                    "volume comes back when you stop.",
                tag = "setting_mute_phone",
                checked = silenceThisPhone,
                onCheckedChange = { enabled ->
                    scope.launch { settings.setSilenceThisPhone(enabled) }
                },
            )

            HorizontalDivider()

            ActionRow(
                title = "Volume buttons",
                description = "Your phone's volume buttons control the speakers while you " +
                    "stream. Tap here if they don't.",
                tag = "setting_volume_buttons",
                onClick = { explainingVolumeKeys = true },
            )

            if (explainingVolumeKeys) VolumeKeyHelpDialog(onDismiss = { explainingVolumeKeys = false })

            HorizontalDivider()

            ActionRow(
                title = "Add the speaker tile to Quick Settings",
                description = "Start streaming in two taps, without opening the app.",
                tag = "setting_add_tile",
                onClick = { SwitchTileService.requestAdd(context) { tileAdded = true } },
            )

            if (tileAdded) TileAddedDialog(onDismiss = { tileAdded = false })

            HorizontalDivider()

            Text(
                text = "Buffer depth",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
            )
            Text(
                text = "How much audio is sent ahead to the speaker. More depth provides " +
                    "a more reliable stream on a weak Wi-Fi; less makes pausing and " +
                    "skipping respond faster. Two seconds suits most speakers. If a " +
                    "speaker goes silent after you change this, reset back to the " +
                    "original value.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            BufferDepth.entries.forEach { depth ->
                ChoiceRow(
                    depth.label,
                    tag = "buffer_${depth.name.lowercase()}",
                    selected = bufferDepth == depth,
                ) {
                    scope.launch { settings.setBufferDepth(depth) }
                }
            }

            HorizontalDivider(Modifier.padding(top = 8.dp))

            Text(
                text = "Keep trying to reconnect for",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
            )
            Text(
                text = "If a speaker drops off, for example when the Wi-Fi goes away, " +
                    "AirTone keeps trying to reach it for this long.",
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

            ActionRow(
                title = "Libraries used",
                description = "AirTone is free software under the GPL. These are the open-source projects it is built on.",
                tag = "setting_licences",
                onClick = onLicences,
            )

            HorizontalDivider()

            ActionRow(
                title = "Privacy policy",
                description = "No accounts, no servers, no tracking.",
                tag = "setting_privacy",
                onClick = onPrivacy,
            )

            HorizontalDivider()

            ActionRow(
                title = "AirTone is open source!",
                description = "See the code, report a problem or suggest a feature on GitHub.",
                tag = "setting_source",
                onClick = { uriHandler.openUri("https://github.com/ei-man/airtone") },
            )

            HorizontalDivider()

            SwitchRow(
                title = "Advanced mode",
                description = "Shows technical details and more settings. You don't " +
                    "need any of it to stream.",
                tag = "setting_technical_details",
                checked = showTechnicalDetails,
                onCheckedChange = { enabled ->
                    scope.launch { settings.setShowTechnicalDetails(enabled) }
                },
            )

            // Diagnostics below.
            if (!showTechnicalDetails) return@Column

            HorizontalDivider()

            if (ConsentShortcut.isSupported) {
                ConsentShortcutRow()

                HorizontalDivider()
            }

            Text(
                text = "AirPlay version",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
            )
            Text(
                text = "Automatic uses AirPlay 2 when a speaker offers it, and falls back " +
                    "to AirPlay 1 for a speaker that will not take it. A speaker that " +
                    "fell back is remembered until this is changed.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            ChoiceRow("Automatic", tag = "airplay_automatic", airPlayVersion == AirPlayVersion.AUTOMATIC) {
                scope.launch { settings.setAirPlayVersion(AirPlayVersion.AUTOMATIC) }
            }
            ChoiceRow("Always AirPlay 1", tag = "airplay_1", airPlayVersion == AirPlayVersion.AIRPLAY_1) {
                scope.launch { settings.setAirPlayVersion(AirPlayVersion.AIRPLAY_1) }
            }

            HorizontalDivider(Modifier.padding(top = 8.dp))

            ActionRow(
                title = "Export protocol log",
                description = "${protocolLog.sizeBytes / 1024} KB recorded. Handshake, " +
                    "timing and audio events with millisecond timing, enough to " +
                    "reconstruct a dropout. Speaker passwords are never recorded.",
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

/** Each theme as a miniature: its backdrop, a card, and a playing card. */
@Composable
private fun ThemePicker(current: AppTheme, dark: Boolean, onSelect: (AppTheme) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppTheme.entries.forEach { theme ->
            val look = theme.look(dark)
            val selected = theme == current
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.width(72.dp),
            ) {
                Column(
                    modifier = Modifier
                        .size(width = 64.dp, height = 88.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .drawBehind { look.backdrop.forEach { drawRect(it) } }
                        .border(
                            width = if (selected) 3.dp else 1.dp,
                            color = if (selected) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.outlineVariant
                            },
                            shape = RoundedCornerShape(14.dp),
                        )
                        .clickable(onClickLabel = theme.label) { onSelect(theme) }
                        // Qualified: bare `selected` is the val.
                        .semantics { this.selected = selected }
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val shape = RoundedCornerShape(6.dp)
                    Box(
                        Modifier.fillMaxWidth().height(28.dp).clip(shape).background(look.activeFill)
                            .then(look.activeEdge?.let { Modifier.border(1.dp, it, shape) } ?: Modifier),
                        contentAlignment = Alignment.BottomStart,
                    ) {
                        Box(
                            Modifier.padding(5.dp).fillMaxWidth(0.6f).height(4.dp)
                                .background(look.sliderFill ?: SolidColor(look.active.primary), CircleShape),
                        )
                    }
                    repeat(2) {
                        Box(
                            Modifier.fillMaxWidth().height(14.dp).clip(shape).background(look.card)
                                .then(look.cardEdge?.let { Modifier.border(1.dp, it, shape) } ?: Modifier),
                        )
                    }
                }
                Spacer(Modifier.size(4.dp))
                Text(
                    text = theme.label,
                    style = MaterialTheme.typography.labelSmall,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** [tag] goes on the row; each option gets it with its name appended. */
@Composable
private fun <T : Enum<T>> ChoiceDropdown(
    title: String,
    tag: String,
    current: T,
    options: List<T>,
    label: (T) -> String,
    onSelect: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .testTag(tag)
                .clickable { open = true }
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.size(2.dp))
            Text(
                text = label(current),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            offset = DpOffset(16.dp, 0.dp),
        ) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(label(option)) },
                    onClick = {
                        open = false
                        onSelect(option)
                    },
                    leadingIcon = {
                        if (option == current) Icon(Icons.Default.Check, contentDescription = null)
                    },
                    modifier = Modifier.testTag("${tag}_${option.name.lowercase()}"),
                )
            }
        }
    }
}

/** [tag] goes on the radio, as on the switch below. */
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

/** [tag] goes on the switch, the node that carries `checked`. */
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
