package com.airtone.ui.speakers

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.airtone.R
import com.airtone.ui.theme.LocalBold
import com.airtone.model.AirPlayVolume
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionState
import com.airtone.ui.iconRes
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/**
 * Every speaker on the network, with what is playing in one card at the top.
 * Shared by the main screen and the Quick Settings panel.
 */
@Composable
fun SpeakerList(
    receivers: List<Receiver>,
    controls: SpeakerControls,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
) {
    val session = controls.session
    val memberIds = session.receivers.mapTo(HashSet()) { it.receiver.id }
    // From the session: a speaker that stops advertising mid-stream still plays.
    // The discovered copy where there is one, so a rename shows at once.
    val latest = receivers.associateBy { it.id }
    val playing = session.activeReceivers.map { latest[it.receiver.id] ?: it.receiver }
    val refused = session.failedReceivers.map { latest[it.receiver.id] ?: it.receiver }
    val others = receivers.filter { it.id !in memberIds }

    // Failures clear themselves. Timed here, so scrolling a row away doesn't
    // restart its clock.
    refused.forEach { receiver ->
        key(receiver.id) {
            LaunchedEffect(Unit) {
                delay(FAILURE_LINGER_SECONDS * 1000L)
                controls.onRemove(receiver.id)
            }
        }
    }

    LazyColumn(
        modifier = modifier.testTag("receiver_list"),
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val row: @Composable (Receiver) -> Unit = { receiver ->
            SpeakerRow(receiver = receiver, controls = controls)
        }

        if (playing.isNotEmpty()) {
            item(key = "playing") {
                PlayingPanel(
                    playing = playing,
                    controls = controls,
                    groupLevel = groupLevel(session, controls.volumeLevels)
                        .takeIf { playing.size > 1 },
                    row = row,
                )
            }
        }

        items(refused + others, key = { it.id }) { receiver ->
            SpeakerCard(
                playing = false,
                modifier = Modifier.testTag("other_speaker"),
            ) {
                row(receiver)
            }
        }
    }
}

@Composable
private fun SpeakerCard(
    playing: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val bold = LocalBold.current
    when {
        playing && bold -> MaterialTheme(colorScheme = scheme.onPrimarySurface()) {
            Card(
                modifier = modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = scheme.primary),
                content = content,
            )
        }

        playing || bold -> OutlinedCard(
            modifier = modifier.fillMaxWidth(),
            colors = CardDefaults.outlinedCardColors(
                containerColor = if (playing) scheme.surfaceContainer else scheme.surfaceContainerLowest,
            ),
            border = BorderStroke(1.dp, scheme.primary),
            content = content,
        )

        else -> Card(
            modifier = modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer),
            content = content,
        )
    }
}

/**
 * The scheme turned inside out for content on [ColorScheme.primary], so stock
 * switches, sliders and chips stay readable there.
 */
private fun ColorScheme.onPrimarySurface(): ColorScheme {
    val on = onPrimary
    val base = primary
    return copy(
        primary = on,
        onPrimary = base,
        secondaryContainer = lerp(base, on, 0.25f),
        onSecondaryContainer = on,
        surface = base,
        surfaceContainer = base,
        surfaceContainerHighest = lerp(base, on, 0.2f),
        onSurface = on,
        onSurfaceVariant = lerp(base, on, 0.8f),
        outline = lerp(base, on, 0.6f),
        outlineVariant = lerp(base, on, 0.3f),
        // The words say what went wrong; red on the accent wouldn't read.
        error = on,
    )
}

/** What switching this row on would do, once it is not already on. */
private enum class RowIntent {
    START,
    RETRY,
    PASSWORD,
    NONE,
}

private fun intentFor(
    receiver: Receiver,
    status: ReceiverStatus?,
    session: SessionState,
): RowIntent {
    val groupRate = (session as? SessionState.Active)?.sampleRate
    if (!receiver.isSupported || (groupRate != null && !receiver.canStreamAt(groupRate))) return RowIntent.NONE

    val failedLink = status?.stage as? ReceiverStatus.Stage.Failed
    val failedSession = (session as? SessionState.Failed)?.takeIf { it.receiver?.id == receiver.id }
    return when {
        failedLink?.needsPassword == true || failedSession?.needsPassword == true ->
            RowIntent.PASSWORD

        failedLink != null || failedSession != null -> RowIntent.RETRY
        status != null -> RowIntent.NONE
        else -> RowIntent.START
    }
}

@Composable
private fun PlayingPanel(
    playing: List<Receiver>,
    controls: SpeakerControls,
    groupLevel: Int?,
    row: @Composable (Receiver) -> Unit,
) {
    var explainVolumeModes by remember { mutableStateOf(false) }
    if (explainVolumeModes) {
        VolumeModeDialog(onDismiss = { explainVolumeModes = false })
    }

    SpeakerCard(
        playing = true,
        modifier = Modifier.testTag("speaker_group"),
    ) {
        val scheme = MaterialTheme.colorScheme
        if (groupLevel != null) {
            SpeakerListItem(
                name = "Active speakers",
                nameColor = scheme.primary,
                leading = {
                    Icon(
                        painter = painterResource(R.drawable.ic_receiver_group),
                        contentDescription = null,
                        tint = scheme.primary,
                        modifier = Modifier.size(GLYPH_WIDTH),
                    )
                },
                // By the title: on the slider row it would cost a third of the slider.
                slider = {
                    VolumeSlider(
                        level = groupLevel,
                        description = "Volume for all speakers",
                        onChange = { controls.onGroupVolumeChange(it, controls.scaleVolume) },
                        modifier = Modifier.testTag("group_volume"),
                    )
                },
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // The label shows the mode, so the colour stays fixed.
                        FilterChip(
                            selected = true,
                            onClick = { controls.onScaleVolumeChange(!controls.scaleVolume) },
                            label = {
                                Text(
                                    text = if (controls.scaleVolume) "Scale" else "Same",
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                )
                            },
                            // In the chip, so the title keeps its room on a 411 dp screen.
                            trailingIcon = {
                                Icon(
                                    imageVector = Icons.Outlined.Info,
                                    contentDescription = "What Same and Scale mean",
                                    modifier = Modifier
                                        .size(FilterChipDefaults.IconSize)
                                        .clip(CircleShape)
                                        .clickable { explainVolumeModes = true }
                                        .testTag("explain_volume_modes"),
                                )
                            },
                            modifier = Modifier
                                .testTag("scale_volume")
                                .semantics {
                                    contentDescription = if (controls.scaleVolume) {
                                        "Speakers keep different volumes. Tap to set them all the same."
                                    } else {
                                        "Speakers share one volume. Tap to give them different volumes."
                                    }
                                },
                        )
                        Spacer(Modifier.width(8.dp))
                        // Always on: the panel exists only while playing. Stops all.
                        Switch(
                            checked = true,
                            onCheckedChange = { controls.onStop() },
                            modifier = Modifier
                                .testTag("stop_all")
                                .semantics {
                                    contentDescription = "Stop playing to all speakers"
                                },
                        )
                    }
                },
            )
            Separator()
        }
        playing.forEachIndexed { index, receiver ->
            if (index > 0) Separator()
            row(receiver)
        }
    }
}

/** Matched by its button label: a `testTag` does not reach into a Dialog's own window. */
@Composable
private fun VolumeModeDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("Got it") } },
        title = { Text("Volume for several speakers") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Same — every speaker plays at one level. Moving the " +
                        "“Active speakers” slider writes that level to all " +
                        "active speakers.",
                )
                Text(
                    "Scale — speakers keep the gaps between them, so a " +
                        "kitchen set quieter than the living room stays " +
                        "quieter. Moving the “Active speakers” slider shifts " +
                        "all active speaker volumes by the same amount.",
                )
            }
        },
    )
}

@Composable
private fun Separator() {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

/**
 * The mean of the live levels; [com.airtone.streaming.StreamingController.setGroupVolume]
 * moves them by the delta.
 */
private fun groupLevel(session: SessionState, levels: Map<String, Int>): Int {
    val live = session.activeReceivers.mapNotNull { levels[it.receiver.id] }
    return if (live.isEmpty()) 0 else live.average().roundToInt()
}

@Composable
private fun SpeakerRow(receiver: Receiver, controls: SpeakerControls) {
    val scheme = MaterialTheme.colorScheme
    val session = controls.session
    val status = session.statusFor(receiver.id)
    val intent = intentFor(receiver, status, session)
    // A receiver at another rate can't join, but plays on its own.
    val groupSampleRate = (session as? SessionState.Active)?.sampleRate
    val compatible = groupSampleRate == null || receiver.canStreamAt(groupSampleRate)
    val member = status?.isLive == true

    // The row and its switch are one gesture. Adding a failed receiver retries it.
    val toggle = {
        when {
            member -> controls.onRemove(receiver.id)
            intent == RowIntent.PASSWORD -> controls.onEnterPassword(receiver)
            intent == RowIntent.NONE -> Unit
            session.isActive -> controls.onAdd(receiver)
            else -> controls.onPlay(receiver)
        }
    }

    val actionLabel = when {
        member -> "Stop playing to ${receiver.displayName}"
        intent == RowIntent.PASSWORD -> "Enter the password for ${receiver.displayName}"
        intent == RowIntent.NONE -> null
        session.isActive -> "Also play on ${receiver.displayName}"
        else -> "Start playing to ${receiver.displayName}"
    }

    val inspect = controls.onInspect?.takeIf { controls.showTechnicalDetails }
    var renaming by remember { mutableStateOf(false) }
    if (renaming) {
        NicknameDialog(
            receiver = receiver,
            onSave = { controls.onNicknameChange(receiver.id, it) },
            onDismiss = { renaming = false },
        )
    }

    val subtitle = subtitleFor(
        receiver = receiver,
        status = status,
        intent = intent,
        compatible = compatible,
        showTechnicalDetails = controls.showTechnicalDetails,
    )

    SpeakerListItem(
        itemModifier = Modifier
            .clickable(enabled = member || intent != RowIntent.NONE, onClick = toggle)
            .semantics {
                actionLabel?.let { onClick(label = it, action = null) }
            },
        leading = {
            Icon(
                painter = painterResource(receiver.kind.iconRes),
                contentDescription = if (member) "Currently streaming here" else null,
                tint = if (member) scheme.primary else scheme.onSurfaceVariant,
                modifier = Modifier.size(GLYPH_WIDTH),
            )
        },
        name = receiver.displayName,
        nameColor = scheme.onSurface,
        supporting = subtitle?.let {
            {
                Text(
                    text = it,
                    // bodyMedium truncates before the sample rate.
                    style = MaterialTheme.typography.bodySmall,
                    color = when {
                        status != null && !member || !receiver.isSupported -> scheme.error
                        else -> scheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        slider = if (receiver.isSupported || inspect != null) {
            {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (receiver.isSupported) {
                        VolumeSlider(
                            level = controls.volumeLevels[receiver.id] ?: AirPlayVolume.DEFAULT_LEVEL,
                            description = "Volume for ${receiver.displayName}",
                            onChange = { level -> controls.onVolumeChange(receiver.id, level) },
                            active = member,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    if (inspect != null) {
                        Box(Modifier.width(SWITCH_WIDTH), contentAlignment = Alignment.Center) {
                            IconButton(onClick = { inspect(receiver) }) {
                                Icon(
                                    imageVector = Icons.Outlined.Info,
                                    contentDescription = "Details for ${receiver.displayName}",
                                    tint = scheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        } else {
            null
        },
        nameBadge = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (receiver.requiresPassword) {
                    Spacer(Modifier.width(8.dp))
                    Icon(
                        imageVector = Icons.Outlined.Lock,
                        contentDescription = "Password required",
                        tint = scheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
                IconButton(
                    onClick = { renaming = true },
                    modifier = Modifier.size(32.dp).testTag("rename"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Edit,
                        contentDescription = "Rename ${receiver.displayName}",
                        tint = scheme.outline,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        },
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ProtocolMenu(
                    receiver = receiver,
                    switchable = status == null,
                    controls = controls,
                )
                Spacer(Modifier.width(8.dp))
                if (!receiver.isSupported) {
                    Box(
                        modifier = Modifier.size(BUTTON_SIZE),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Warning,
                            contentDescription = "Cannot be used",
                            tint = scheme.error,
                        )
                    }
                } else {
                    Switch(
                        checked = member,
                        onCheckedChange = { toggle() },
                        enabled = member || intent != RowIntent.NONE,
                        modifier = Modifier.semantics {
                            actionLabel?.let { contentDescription = it }
                        },
                    )
                }
            }
        },
    )
}

/**
 * The protocol a speaker is reached over, and the choice of it where it offers
 * more than one. A session fixes it, so the choice is only offered before one
 * starts.
 */
@Composable
private fun ProtocolMenu(receiver: Receiver, switchable: Boolean, controls: SpeakerControls) {
    val scheme = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    var trimming by remember { mutableStateOf(false) }
    val hasMenu = receiver.protocols.size > 1 || receiver.protocol == Protocol.DLNA
    val label = @Composable {
        // One width for every row, so the labels and the buttons beside them line up.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
            modifier = Modifier
                .width(PROTOCOL_LABEL_WIDTH)
                .padding(start = 8.dp, end = if (hasMenu) 2.dp else 8.dp, top = 2.dp, bottom = 2.dp),
        ) {
            Text(
                text = receiver.protocol.label,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
            )
            if (hasMenu) {
                Icon(
                    imageVector = Icons.Outlined.ArrowDropDown,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }

    Box {
        if (hasMenu) {
            Surface(
                onClick = { open = true },
                shape = MaterialTheme.shapes.small,
                color = scheme.secondaryContainer,
                contentColor = scheme.onSecondaryContainer,
                modifier = Modifier
                    .testTag("protocol_menu")
                    .semantics { contentDescription = "Plays over ${receiver.protocol.label}. Tap to change." },
                content = label,
            )
        } else {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = scheme.secondaryContainer,
                contentColor = scheme.onSecondaryContainer,
                content = label,
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            receiver.protocols.forEach { protocol ->
                DropdownMenuItem(
                    text = { Text(protocol.label) },
                    enabled = switchable || protocol == receiver.protocol,
                    trailingIcon = if (protocol == receiver.protocol) {
                        { Icon(Icons.Outlined.Check, contentDescription = "Selected") }
                    } else {
                        null
                    },
                    onClick = {
                        open = false
                        if (protocol != receiver.protocol) controls.onProtocolChange(receiver.id, protocol)
                    },
                )
            }
            if (receiver.protocol == Protocol.DLNA) {
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text("Sync offset…") },
                    onClick = {
                        open = false
                        trimming = true
                    },
                )
            }
        }
    }

    if (trimming) {
        SyncOffsetDialog(
            receiver = receiver,
            millis = controls.dlnaOffsets[receiver.id] ?: 0,
            playing = !switchable,
            onChange = { controls.onOffsetChange(receiver.id, it) },
            onPreview = { controls.onOffsetPreview(receiver.id, it) },
            onDismiss = { trimming = false },
        )
    }
}

@Composable
private fun NicknameDialog(receiver: Receiver, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var value by remember { mutableStateOf(receiver.displayName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = {
                    // The original name kept as it is sets no nickname.
                    onSave(if (value.trim() == receiver.name) "" else value)
                    onDismiss()
                },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        title = { Text("Rename speaker") },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                label = { Text("Nickname") },
                placeholder = { Text("(no nickname)") },
                supportingText = { Text("Original name: ${receiver.name}") },
                trailingIcon = if (value.isNotEmpty()) {
                    {
                        IconButton(onClick = { value = "" }) {
                            Icon(Icons.Outlined.Close, contentDescription = "Clear")
                        }
                    }
                } else {
                    null
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
    )
}

@Composable
private fun SyncOffsetDialog(
    receiver: Receiver,
    millis: Int,
    playing: Boolean,
    onChange: (Int) -> Unit,
    onPreview: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var value by remember { mutableStateOf(millis.toFloat()) }
    val cancel = {
        if (playing) onPreview(millis)
        onDismiss()
    }
    AlertDialog(
        onDismissRequest = cancel,
        confirmButton = {
            TextButton(
                onClick = {
                    onChange(value.roundToInt())
                    onDismiss()
                },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = cancel) { Text("Cancel") } },
        title = { Text("Sync offset for ${receiver.displayName}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "If this speaker sounds behind the others, move the offset " +
                        "left; if it is ahead, move it right.",
                )
                Text(
                    text = "${value.roundToInt()} ms",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.fillMaxWidth(),
                )
                Slider(
                    value = value,
                    onValueChange = {
                        if (playing && it.roundToInt() != value.roundToInt()) onPreview(it.roundToInt())
                        value = it
                    },
                    valueRange = -OFFSET_RANGE_MILLIS..OFFSET_RANGE_MILLIS,
                    steps = (2 * OFFSET_RANGE_MILLIS / OFFSET_STEP_MILLIS).toInt() - 1,
                    modifier = Modifier.semantics { contentDescription = "Sync offset in milliseconds" },
                )
                if (playing) {
                    Text(
                        text = "Heard as you move it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
    )
}

@Composable
private fun SpeakerListItem(
    name: String,
    nameColor: Color,
    // On the item, not the column, so it doesn't fight the slider.
    itemModifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    nameBadge: (@Composable () -> Unit)? = null,
    supporting: (@Composable () -> Unit)? = null,
    slider: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth()) {
        ListItem(
            modifier = itemModifier.fillMaxWidth(),
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            leadingContent = {
                // Reserved even when empty, so names line up.
                Box(Modifier.size(GLYPH_WIDTH), contentAlignment = Alignment.Center) {
                    leading?.invoke()
                }
            },
            headlineContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = name,
                        color = nameColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    nameBadge?.invoke()
                }
            },
            trailingContent = trailing ?: { Spacer(Modifier.width(BUTTON_SIZE)) },
        )
        // Below the item, not in its supporting slot: the buttons beside the name
        // would leave it a few characters.
        supporting?.let {
            Box(Modifier.offset(y = (-8).dp).padding(start = 16.dp + GLYPH_WIDTH + 16.dp, end = 16.dp)) { it() }
        }
        // Not in the supporting slot, where ListItem would centre the glyph on it.
        slider?.let {
            Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) { it() }
        }
    }
}

@Composable
private fun VolumeSlider(
    level: Int,
    description: String,
    onChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    // False when not connected: the level is a request, not a reading.
    active: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    val levelStyle = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum")
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Slider(
            value = level.toFloat(),
            onValueChange = { onChange(it.roundToInt()) },
            valueRange = 0f..100f,
            colors = if (active) {
                SliderDefaults.colors()
            } else {
                SliderDefaults.colors(
                    thumbColor = scheme.outline,
                    activeTrackColor = scheme.outline,
                )
            },
            modifier = Modifier.weight(1f).semantics { contentDescription = description },
        )
        // Sized for "100" with even-width digits, so the slider never shifts.
        Box(contentAlignment = Alignment.CenterEnd, modifier = Modifier.padding(start = 12.dp)) {
            Text(
                text = "100",
                style = levelStyle,
                color = Color.Transparent,
                modifier = Modifier.clearAndSetSemantics {},
            )
            Text(
                text = level.toString(),
                style = levelStyle,
                color = if (active) scheme.onSurface else scheme.onSurfaceVariant,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

private fun subtitleFor(
    receiver: Receiver,
    status: ReceiverStatus?,
    intent: RowIntent,
    compatible: Boolean,
    showTechnicalDetails: Boolean,
): String? {
    val caps = receiver.capabilities
    val state = when {
        !receiver.isSupported -> receiver.unsupportedReason
        status != null -> memberWord(status)
        intent == RowIntent.PASSWORD -> "Needs a password"
        intent == RowIntent.RETRY -> "Didn't connect. Turn it on to try again."
        !compatible -> "Cannot play at the same time as the others"
        receiver.requiresPassword -> "Needs a password"
        else -> null
    }
    if (!showTechnicalDetails) return state

    val format = buildString {
        append(receiver.formatLabel)
        append(" · ")
        if (receiver.protocol == Protocol.AIRPLAY) {
            append("${caps.sampleRate / 1000f} kHz")
            append(" · ")
            append(if (caps.channels == 2) "Stereo" else "${caps.channels} ch")
        } else {
            append("follows the group")
        }
    }
    return if (state == null) format else "$state · $format"
}

private fun memberWord(status: ReceiverStatus): String? = when (val stage = status.stage) {
    is ReceiverStatus.Stage.Streaming -> null
    is ReceiverStatus.Stage.Connecting -> "Connecting…"
    is ReceiverStatus.Stage.Reconnecting -> "Reconnecting…"
    is ReceiverStatus.Stage.Failed -> stage.message
}

private const val FAILURE_LINGER_SECONDS = 15

private const val OFFSET_RANGE_MILLIS = 1000f
private const val OFFSET_STEP_MILLIS = 10f

/** The M3 icon-button container, for the rows that hold a placeholder instead. */
private val BUTTON_SIZE = 40.dp

/** Fits "AirPlay" and its menu arrow. */
private val PROTOCOL_LABEL_WIDTH = 72.dp

/** The M3 switch, for the button centred under it. */
private val SWITCH_WIDTH = 52.dp

/** The receiver drawables are drawn for 24 dp. */
private val GLYPH_WIDTH = 24.dp
