package com.airtone.ui.settings

import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.AirToneApplication
import com.airtone.R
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
import com.airtone.ui.theme.lookSwitchColors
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
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
        ) {
            Group("Look") {
                ThemePicker(
                    current = theme,
                    dark = LocalLook.current.dark,
                    onSelect = { scope.launch { settings.setTheme(it) } },
                )
                ChoiceDropdown(
                    icon = R.drawable.ic_line_eye,
                    title = "Light or dark",
                    tag = "setting_appearance",
                    current = appearance,
                    options = Appearance.entries,
                    label = { it.label },
                    onSelect = { scope.launch { settings.setAppearance(it) } },
                )
            }

            Group("Playback") {
                SwitchRow(
                    icon = R.drawable.ic_line_mute,
                    title = "Mute this phone while streaming",
                    description = "So the sound only comes from the speakers. Your phone's " +
                        "volume comes back when you stop.",
                    tag = "setting_mute_phone",
                    checked = silenceThisPhone,
                    onCheckedChange = { enabled ->
                        scope.launch { settings.setSilenceThisPhone(enabled) }
                    },
                )
                Divider()
                ActionRow(
                    icon = R.drawable.ic_line_vol,
                    title = "Volume buttons",
                    description = "Your phone's volume buttons control the speakers while you " +
                        "stream. Tap here if they don't.",
                    tag = "setting_volume_buttons",
                    onClick = { explainingVolumeKeys = true },
                )
                Divider()
                ActionRow(
                    icon = R.drawable.ic_line_tile,
                    title = "Add the speaker tile to Quick Settings",
                    description = "Start streaming in two taps, without opening the app.",
                    tag = "setting_add_tile",
                    onClick = { SwitchTileService.requestAdd(context) { tileAdded = true } },
                )
                Divider()
                SettingRow(
                    icon = R.drawable.ic_line_buffer,
                    title = "Buffer depth",
                    description = "How much audio is sent ahead to the speaker. More is steadier " +
                        "on a weak Wi-Fi; less makes pausing and skipping respond faster. If a " +
                        "speaker goes silent after a change, go back to 2 s.",
                ) {
                    Segments(
                        options = BufferDepth.entries,
                        selected = bufferDepth,
                        label = { if (it.millis % 1000 == 0) "${it.millis / 1000} s" else "${it.millis / 1000f} s" },
                        tag = { "buffer_${it.name.lowercase()}" },
                        onSelect = { scope.launch { settings.setBufferDepth(it) } },
                    )
                }
                Divider()
                val custom = reconnectWindow !in ReconnectWindow.PRESETS
                SettingRow(
                    icon = R.drawable.ic_line_repeat,
                    title = "Keep trying to reconnect for",
                    description = "If a speaker drops off, for example when the Wi-Fi goes away, " +
                        "AirTone keeps trying to reach it for this long.",
                ) {
                    Segments(
                        options = ReconnectWindow.PRESETS,
                        selected = reconnectWindow.takeUnless { custom },
                        label = { window -> window.seconds?.let { "${it / 60} min" } ?: "No limit" },
                        tag = { "reconnect_${it.seconds ?: "until_stopped"}" },
                        onSelect = { scope.launch { settings.setReconnectWindow(it) } },
                    )
                    Text(
                        text = if (custom) "Your own: ${reconnectWindow.label}" else "Set your own…",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .padding(top = 6.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { editingReconnectWindow = true }
                            .padding(vertical = 6.dp)
                            .testTag("reconnect_custom"),
                    )
                }
            }

            Group("About") {
                ActionRow(
                    icon = R.drawable.ic_line_lock,
                    title = "Privacy policy",
                    description = "No accounts, no servers, no tracking.",
                    tag = "setting_privacy",
                    onClick = onPrivacy,
                )
                Divider()
                ActionRow(
                    icon = R.drawable.ic_line_book,
                    title = "Libraries used",
                    description = "AirTone is free software under the GPL. These are the open-source projects it is built on.",
                    tag = "setting_licences",
                    onClick = onLicences,
                )
                Divider()
                ActionRow(
                    icon = R.drawable.ic_line_code,
                    title = "AirTone is open source!",
                    description = "See the code, report a problem or suggest a feature on GitHub.",
                    tag = "setting_source",
                    onClick = { uriHandler.openUri("https://github.com/ei-man/airtone") },
                )
            }

            Group("Advanced") {
                SwitchRow(
                    icon = R.drawable.ic_line_flask,
                    title = "Advanced mode",
                    description = "Shows technical details and more settings. You don't " +
                        "need any of it to stream.",
                    tag = "setting_technical_details",
                    checked = showTechnicalDetails,
                    onCheckedChange = { enabled ->
                        scope.launch { settings.setShowTechnicalDetails(enabled) }
                    },
                )
                if (showTechnicalDetails) {
                    if (ConsentShortcut.isSupported) {
                        Divider()
                        ConsentShortcutRow()
                    }
                    Divider()
                    SettingRow(
                        icon = R.drawable.ic_line_airplay,
                        title = "AirPlay version",
                        description = "Automatic uses AirPlay 2 when a speaker offers it, and falls " +
                            "back to AirPlay 1 for a speaker that will not take it. A speaker that " +
                            "fell back is remembered until this is changed.",
                    ) {
                        Segments(
                            options = listOf(AirPlayVersion.AUTOMATIC, AirPlayVersion.AIRPLAY_1),
                            selected = airPlayVersion,
                            label = { if (it == AirPlayVersion.AUTOMATIC) "Automatic" else "Always AirPlay 1" },
                            tag = { if (it == AirPlayVersion.AUTOMATIC) "airplay_automatic" else "airplay_1" },
                            onSelect = { scope.launch { settings.setAirPlayVersion(it) } },
                        )
                    }
                    Divider()
                    ActionRow(
                        icon = R.drawable.ic_line_export,
                        title = "Export protocol log",
                        description = "${protocolLog.sizeBytes / 1024} KB recorded. Handshake, " +
                            "timing and audio events with millisecond timing, enough to " +
                            "reconstruct a dropout. Speaker passwords are never recorded.",
                        tag = "setting_export_log",
                        onClick = { exportLauncher.launch(exportFileName()) },
                    )
                }
            }

            if (explainingVolumeKeys) VolumeKeyHelpSheet(onDismiss = { explainingVolumeKeys = false })
            if (tileAdded) TileAddedDialog(onDismiss = { tileAdded = false })
            if (editingReconnectWindow) {
                ReconnectWindowSheet(
                    current = reconnectWindow,
                    onConfirm = { window ->
                        editingReconnectWindow = false
                        scope.launch { settings.setReconnectWindow(window) }
                    },
                    onDismiss = { editingReconnectWindow = false },
                )
            }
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
            .padding(start = 12.dp, end = 12.dp, top = 16.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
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

/** A heading and the rows under it, on one card in the theme's style. */
@Composable
private fun Group(title: String, content: @Composable ColumnScope.() -> Unit) {
    val look = LocalLook.current
    Text(
        text = title.uppercase(),
        style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 1.sp),
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 6.dp, top = 20.dp, bottom = 8.dp),
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(look.cardShape)
            .background(look.card)
            .then(look.cardEdge?.let { Modifier.border(1.dp, it, look.cardShape) } ?: Modifier),
        content = content,
    )
}

@Composable
private fun Divider() {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
}

/** One row: icon, title and description, with [trailing] beside them or [below] them. */
@Composable
private fun SettingRow(
    @DrawableRes icon: Int,
    title: String,
    description: String? = null,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
    below: (@Composable ColumnScope.() -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = if (below == null) Alignment.CenterVertically else Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (description != null) {
                Spacer(Modifier.size(2.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (below != null) {
                Spacer(Modifier.size(10.dp))
                below()
            }
        }
        trailing?.invoke()
    }
}

/** A one-tap choice; each option gets its own [tag]. None is shown chosen when [selected] is null. */
@Composable
private fun <T> Segments(
    options: List<T>,
    selected: T?,
    label: (T) -> String,
    tag: (T) -> String,
    onSelect: (T) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(scheme.surfaceVariant)
            .padding(3.dp),
    ) {
        options.forEach { option ->
            val chosen = option == selected
            Text(
                text = label(option),
                style = MaterialTheme.typography.labelLarge,
                color = if (chosen) scheme.onPrimary else scheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 1,
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(11.dp))
                    .background(if (chosen) scheme.primary else Color.Transparent)
                    .selectable(selected = chosen, role = Role.RadioButton) { onSelect(option) }
                    .padding(vertical = 9.dp)
                    .testTag(tag(option)),
            )
        }
    }
}

/** [tag] goes on the row; each option gets it with its name appended. */
@Composable
private fun <T : Enum<T>> ChoiceDropdown(
    @DrawableRes icon: Int,
    title: String,
    tag: String,
    current: T,
    options: List<T>,
    label: (T) -> String,
    onSelect: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        SettingRow(
            icon = icon,
            title = title,
            modifier = Modifier.testTag(tag).clickable { open = true },
            trailing = {
                Text(
                    text = label(current),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            },
        )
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

@Composable
internal fun ActionRow(
    @DrawableRes icon: Int,
    title: String,
    description: String,
    tag: String,
    onClick: () -> Unit,
) {
    SettingRow(
        icon = icon,
        title = title,
        description = description,
        modifier = Modifier.testTag(tag).clickable(onClick = onClick),
        trailing = {
            Icon(
                painterResource(R.drawable.ic_line_chev),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        },
    )
}

/** [tag] goes on the switch, the node that carries `checked`. */
@Composable
private fun SwitchRow(
    @DrawableRes icon: Int,
    title: String,
    description: String,
    tag: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    SettingRow(
        icon = icon,
        title = title,
        description = description,
        modifier = Modifier.clickable { onCheckedChange(!checked) },
        trailing = {
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                colors = lookSwitchColors(),
                modifier = Modifier.testTag(tag),
            )
        },
    )
}
