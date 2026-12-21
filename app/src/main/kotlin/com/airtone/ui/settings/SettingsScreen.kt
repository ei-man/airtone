package com.airtone.ui.settings

import android.content.ClipData
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.AirToneApplication
import com.airtone.R
import com.airtone.capture.ConsentShortcut
import com.airtone.model.AirPlayVersion
import com.airtone.model.BufferDepth
import com.airtone.model.Receiver
import com.airtone.model.ReconnectWindow
import com.airtone.access.LocalAccess
import com.airtone.access.BillingControls
import com.airtone.access.UpgradeRow
import com.airtone.ui.DetailScreen
import com.airtone.ui.Segments
import com.airtone.ui.permission.NotificationPermission
import com.airtone.ui.rememberOnResume
import com.airtone.ui.switcher.SwitchTileService
import com.airtone.ui.switcher.TileAddedDialog
import com.airtone.ui.theme.LocalLook
import com.airtone.ui.theme.lookSwitchColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.launch

private const val REPOSITORY_URL = "https://github.com/ei-man/airtone"

@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onLicences: () -> Unit,
    onPrivacy: () -> Unit,
    speakers: List<Receiver>,
) {
    val context = LocalContext.current
    val container = (context.applicationContext as AirToneApplication).container
    val settings = container.settings
    val protocolLog = container.protocolLog
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    val clipboard = LocalClipboard.current
    val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }

    val silenceThisPhone by settings.silenceThisPhone.collectAsStateWithLifecycle(initialValue = true)
    val airPlayVersion by settings.airPlayVersion
        .collectAsStateWithLifecycle(initialValue = AirPlayVersion.AUTOMATIC)
    val bufferDepth by settings.bufferDepth
        .collectAsStateWithLifecycle(initialValue = BufferDepth.DEFAULT)
    val sharing by settings.keepSharing.collectAsStateWithLifecycle(initialValue = null)
    val reconnectWindow by settings.reconnectWindow
        .collectAsStateWithLifecycle(initialValue = ReconnectWindow.DEFAULT)
    var dialog by rememberSaveable { mutableStateOf<SettingsDialog?>(null) }
    val showTechnicalDetails by settings.showTechnicalDetails
        .collectAsStateWithLifecycle(initialValue = settings.currentShowTechnicalDetails())
    val savedTheme by settings.theme.collectAsStateWithLifecycle(initialValue = settings.currentTheme())
    val theme = LocalAccess.current.theme(savedTheme)
    val appearance by settings.appearance.collectAsStateWithLifecycle(initialValue = settings.currentAppearance())
    val notificationsEnabled = rememberOnResume { NotificationPermission.enabled(context) }
    val tileInShade by settings.tileAdded.collectAsStateWithLifecycle(initialValue = settings.currentTileAdded())

    // Off the main thread in the container scope: leaving Settings won't abort a large export.
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri != null) container.exportLog(uri)
    }

    var browsing by rememberSaveable { mutableStateOf(false) }
    val scroll = rememberScrollState()
    if (browsing) {
        ThemeBrowser(
            current = theme,
            appearance = appearance,
            speakers = speakers,
            onAppearance = { scope.launch { settings.setAppearance(it) } },
            onApply = {
                scope.launch { settings.setTheme(it) }
                browsing = false
            },
            onBack = { browsing = false },
        )
        return
    }

    DetailScreen("Settings", onBack) { insets ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(insets)
                .verticalScroll(scroll)
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
        ) {
            Group("Look") {
                ActionRow(
                    icon = R.drawable.ic_line_eye,
                    title = "Theme",
                    description = "${theme.label} · ${appearance.label}",
                    tag = "setting_theme",
                    onClick = { browsing = true },
                )
            }

            Group("Playback") {
                SwitchRow(
                    icon = R.drawable.ic_line_mute,
                    title = "Mute phone while streaming",
                    description = "Your phone's volume comes back when you stop.",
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
                    description = "Adjust speaker volume even with the screen off. Tap for help.",
                    tag = "setting_volume_buttons",
                    onClick = { dialog = SettingsDialog.VOLUME_KEYS },
                )
                if (!notificationsEnabled) {
                    Divider()
                    ActionRow(
                        icon = R.drawable.ic_line_bell,
                        title = "Allow notifications",
                        description = NotificationPermission.DESCRIPTION,
                        tag = "setting_notifications",
                        onClick = { NotificationPermission.openSettings(context) },
                    )
                }
                Divider()
                SettingRow(
                    icon = R.drawable.ic_line_timer,
                    title = "Keep screen sharing active",
                    description = "Audio stops with the last speaker. Keep sharing to switch speakers without another prompt.",
                ) {
                    val selected = SharingOption.entries.firstOrNull { it.duration == sharing }
                    Segments(
                        options = SharingOption.entries,
                        selected = selected,
                        label = { it.label },
                        tag = { "sharing_${it.name.lowercase()}" },
                        onSelect = { option -> scope.launch { settings.setKeepSharing(option.duration) } },
                    )
                    TextButton(onClick = { dialog = SettingsDialog.SHARING }) {
                        Text(if (selected == null) "Custom · ${sharing?.label}" else "Custom…")
                    }
                }
                Divider()
                val custom = reconnectWindow !in ReconnectWindow.PRESETS
                SettingRow(
                    icon = R.drawable.ic_line_repeat,
                    title = "Keep trying to reconnect for",
                    description = "When a speaker drops out.",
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
                            .clickable(role = Role.Button) { dialog = SettingsDialog.RECONNECT_WINDOW }
                            .padding(vertical = 6.dp)
                            .testTag("reconnect_custom"),
                    )
                }
            }

            if (!tileInShade || ConsentShortcut.isSupported) {
                Group("Shortcuts") {
                    if (!tileInShade) {
                        ActionRow(
                            icon = R.drawable.ic_line_tile,
                            title = "Add the speaker tile to Quick Settings",
                            description = "Start streaming in two taps, without opening the app.",
                            tag = "setting_add_tile",
                            onClick = {
                                SwitchTileService.requestAdd(
                                    context,
                                    onAdded = { dialog = SettingsDialog.TILE_ADDED },
                                    onByHand = { dialog = SettingsDialog.ADD_TILE_BY_HAND },
                                )
                            },
                        )
                    }
                    if (ConsentShortcut.isSupported) {
                        if (!tileInShade) Divider()
                        ConsentShortcutRow()
                    }
                }
            }

            UpgradeRow()
            Group("Advanced") {
                SwitchRow(
                    icon = R.drawable.ic_line_flask,
                    title = "Detailed mode",
                    description = "Audio formats, speaker details, stream stats and error causes.",
                    tag = "setting_technical_details",
                    checked = showTechnicalDetails,
                    onCheckedChange = { enabled ->
                        scope.launch { settings.setShowTechnicalDetails(enabled) }
                    },
                )
                Divider()
                SettingRow(
                    icon = R.drawable.ic_line_buffer,
                    title = "Buffer depth",
                    description = "More rides out weak Wi-Fi. Less makes pause and skip respond sooner.",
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
                SettingRow(
                    icon = R.drawable.ic_line_airplay,
                    title = "AirPlay version",
                    description = "Automatic uses AirPlay 2 where a speaker offers it.",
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
                    description = "${logSize(protocolLog.sizeBytes)}. For bug reports. Never includes passwords.",
                    tag = "setting_export_log",
                    onClick = { exportLauncher.launch(exportFileName()) },
                )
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
                    description = "Software AirTone is built on.",
                    tag = "setting_licences",
                    onClick = onLicences,
                )
                Divider()
                ActionRow(
                    icon = R.drawable.ic_line_message,
                    title = "Help and feedback",
                    description = "Ask a question, report a bug or share feedback on GitHub.",
                    tag = "setting_contact",
                    onClick = { uriHandler.openUri("$REPOSITORY_URL/issues/new/choose") },
                )
                Divider()
                ActionRow(
                    icon = R.drawable.ic_line_code,
                    title = "Source code",
                    description = "View AirTone on GitHub.",
                    tag = "setting_source",
                    onClick = { uriHandler.openUri(REPOSITORY_URL) },
                )
                SupportRow()
                Divider()
                SettingRow(
                    icon = R.drawable.ic_line_info,
                    title = "Version $version",
                    description = "Tap to copy, for a bug report.",
                    modifier = Modifier.testTag("setting_version").clickable(role = Role.Button) {
                        scope.launch {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("AirTone version", version)))
                        }
                    },
                )
            }

            BillingControls()

            val dismiss = { dialog = null }
            when (dialog) {
                SettingsDialog.VOLUME_KEYS -> VolumeKeyHelpSheet(silenceThisPhone, onDismiss = dismiss)
                SettingsDialog.TILE_ADDED -> TileAddedDialog(added = true, onDismiss = dismiss)
                SettingsDialog.ADD_TILE_BY_HAND -> TileAddedDialog(added = false, onDismiss = dismiss)
                SettingsDialog.SHARING -> DurationSheet(
                    title = "Keep screen sharing active for",
                    current = sharing ?: ReconnectWindow(10),
                    onConfirm = { window ->
                        dialog = null
                        scope.launch { settings.setKeepSharing(window) }
                    },
                    onDismiss = dismiss,
                )
                SettingsDialog.RECONNECT_WINDOW -> DurationSheet(
                    title = "Keep trying for",
                    current = reconnectWindow,
                    onConfirm = { window ->
                        dialog = null
                        scope.launch { settings.setReconnectWindow(window) }
                    },
                    onDismiss = dismiss,
                )
                null -> Unit
            }
        }
    }
}

private fun logSize(bytes: Long): String =
    if (bytes < 1024 * 1024) {
        "${bytes / 1024} KB"
    } else {
        String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }

/** Distinct per export, so repeated exports do not overwrite each other. */
private fun exportFileName(): String {
    val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
        .withZone(ZoneId.systemDefault())
        .format(Instant.now())
    return "airtone-log-$stamp.txt"
}

/** A heading and the rows under it, on one card in the theme's style. */
@Composable
internal fun Group(title: String, content: @Composable ColumnScope.() -> Unit) {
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
internal fun Divider() {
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
        modifier = Modifier.testTag(tag).clickable(role = Role.Button, onClick = onClick),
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

/** [tag] goes on the toggleable row so TalkBack announces one switch while tests still read `checked`. */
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
        modifier = Modifier
            .testTag(tag)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange),
        trailing = {
            Switch(
                checked = checked,
                onCheckedChange = null,
                colors = lookSwitchColors(),
            )
        },
    )
}

private enum class SettingsDialog { VOLUME_KEYS, TILE_ADDED, ADD_TILE_BY_HAND, RECONNECT_WINDOW, SHARING }

private enum class SharingOption(val label: String, val duration: ReconnectWindow?) {
    OFF("Off", null),
    BRIEF("10 seconds", ReconnectWindow(10)),
    UNLIMITED("Until stopped", ReconnectWindow(null)),
}
