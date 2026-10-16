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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.airtone.R
import com.airtone.model.AirPlayVolume
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionState
import com.airtone.ui.iconRes
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/**
 * Every speaker on the network, with what is playing gathered into one card at
 * the top.
 *
 * Shared by the main screen and the Quick Settings panel, which are the same
 * list with different chrome around it: a switch per speaker, a slider per
 * speaker, and one group slider once more than one is playing.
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
    // From the session, not discovery: a speaker that stops advertising while
    // it plays is still playing, and would otherwise lose its row and its ×.
    val playing = session.activeReceivers.map { it.receiver }
    val refused = session.failedReceivers.map { it.receiver }
    val others = receivers.filter { it.id !in memberIds }

    // A failure states itself for long enough to be read and switched back on,
    // then clears itself: with no × there is nothing else to dismiss it. Keyed
    // here rather than on the row so that scrolling one out of view, which
    // disposes it, does not restart its clock.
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

        // A card each: one panel means one thing playing in step, and a
        // speaker that is not in the session is not part of anything.
        items(refused + others, key = { it.id }) { receiver ->
            SpeakerCard(
                border = null,
                modifier = Modifier.testTag("other_speaker"),
            ) {
                row(receiver)
            }
        }
    }
}

@Composable
private fun SpeakerCard(
    border: BorderStroke?,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val color = MaterialTheme.colorScheme.surfaceContainer
    if (border == null) {
        Card(
            modifier = modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = color),
            content = content,
        )
    } else {
        OutlinedCard(
            modifier = modifier.fillMaxWidth(),
            colors = CardDefaults.outlinedCardColors(containerColor = color),
            border = border,
            content = content,
        )
    }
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
        // Already in the session: its switch is on, and turning that off is the
        // only thing left to do to it.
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
    val scheme = MaterialTheme.colorScheme
    var explainVolumeModes by remember { mutableStateOf(false) }
    if (explainVolumeModes) {
        VolumeModeDialog(onDismiss = { explainVolumeModes = false })
    }

    SpeakerCard(
        border = BorderStroke(1.dp, scheme.primary),
        modifier = Modifier.testTag("speaker_group"),
    ) {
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
                // Beside the title rather than beside the chip it explains: on
                // the slider row it would cost the group slider a third of its
                // length.
                nameBadge = {
                    IconButton(
                        onClick = { explainVolumeModes = true },
                        modifier = Modifier.testTag("explain_volume_modes"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Info,
                            contentDescription = "What Same and Different mean",
                            tint = scheme.onSurfaceVariant,
                        )
                    }
                },
                slider = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        VolumeSlider(
                            level = groupLevel,
                            description = "Volume for all speakers",
                            onChange = { controls.onGroupVolumeChange(it, controls.scaleVolume) },
                            modifier = Modifier.weight(1f).testTag("group_volume"),
                        )
                        Spacer(Modifier.width(8.dp))
                        // selected is fixed: the label says which mode it is in,
                        // so the chip must not also change colour under it.
                        FilterChip(
                            selected = true,
                            onClick = { controls.onScaleVolumeChange(!controls.scaleVolume) },
                            label = {
                                // The wider label is laid out under both, so the
                                // chip keeps one width and the slider beside it
                                // does not resize when the mode is toggled.
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = "Different",
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        color = Color.Transparent,
                                        modifier = Modifier.clearAndSetSemantics {},
                                    )
                                    Text(
                                        text = if (controls.scaleVolume) "Different" else "Same",
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                    )
                                }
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
                    }
                },
                trailing = {
                    // On whenever the panel is on screen, since the panel only
                    // exists while something plays: it is the way to stop all
                    // of them at once, not a state that is ever read as off.
                    Switch(
                        checked = true,
                        onCheckedChange = { controls.onStop() },
                        modifier = Modifier
                            .testTag("stop_all")
                            .semantics {
                                contentDescription = "Stop playing to all speakers"
                            },
                    )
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
                    "Different — speakers keep the gaps between them, so a " +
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
    // One resampler and one packet for the group, so a receiver at another
    // rate cannot join this session — playable on its own, though.
    val groupSampleRate = (session as? SessionState.Active)?.sampleRate
    val compatible = groupSampleRate == null || receiver.canStreamAt(groupSampleRate)
    val member = status?.isLive == true

    // The row and its switch are one gesture: a speaker is on or it is off, and
    // there is nothing else a tap on it could sensibly mean. A retry needs no
    // API of its own — adding a failed receiver replaces its link.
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
                    // Denser than ListItem's bodyMedium, which truncates the
                    // technical line before it reaches the sample rate.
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
        slider = if (receiver.isSupported) {
            {
                VolumeSlider(
                    level = controls.volumeLevels[receiver.id] ?: AirPlayVolume.DEFAULT_LEVEL,
                    description = "Volume for ${receiver.displayName}",
                    onChange = { level -> controls.onVolumeChange(receiver.id, level) },
                    active = member,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            null
        },
        nameBadge = if (receiver.requiresPassword || Protocol.DLNA in receiver.protocols) {
            {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (Protocol.DLNA in receiver.protocols) {
                        ProtocolMenu(
                            receiver = receiver,
                            switchable = status == null,
                            controls = controls,
                        )
                    }
                    if (receiver.requiresPassword) {
                        Spacer(Modifier.width(8.dp))
                        Icon(
                            imageVector = Icons.Outlined.Lock,
                            contentDescription = "Password required",
                            tint = scheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        } else {
            null
        },
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                controls.onInspect?.let { inspect ->
                    if (controls.showTechnicalDetails) {
                        IconButton(onClick = { inspect(receiver) }) {
                            Icon(
                                imageVector = Icons.Outlined.Info,
                                contentDescription = "Details for ${receiver.displayName}",
                                tint = scheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                // A switch whether or not anything is playing: starting the
                // first speaker and adding the second are the same act, and a
                // play button beside a switch would make them look like two ideas.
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
 * The protocol a speaker that offers more than one is reached over. A session
 * fixes it, so the choice is only offered before one starts.
 */
@Composable
private fun ProtocolMenu(receiver: Receiver, switchable: Boolean, controls: SpeakerControls) {
    val scheme = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    var trimming by remember { mutableStateOf(false) }

    Box {
        Surface(
            onClick = { open = true },
            shape = MaterialTheme.shapes.small,
            color = scheme.secondaryContainer,
            contentColor = scheme.onSecondaryContainer,
            modifier = Modifier
                .testTag("protocol_menu")
                .semantics { contentDescription = "Plays over ${receiver.protocol.label}. Tap to change." },
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 8.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
            ) {
                Text(
                    text = receiver.protocol.label,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                )
                Icon(
                    imageVector = Icons.Outlined.ArrowDropDown,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            }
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
            onDismiss = { trimming = false },
        )
    }
}

@Composable
private fun SyncOffsetDialog(
    receiver: Receiver,
    millis: Int,
    playing: Boolean,
    onChange: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var value by remember { mutableStateOf(millis.toFloat()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = {
                    onChange(value.roundToInt())
                    onDismiss()
                },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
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
                    onValueChange = { value = it },
                    valueRange = -OFFSET_RANGE_MILLIS..OFFSET_RANGE_MILLIS,
                    steps = (2 * OFFSET_RANGE_MILLIS / OFFSET_STEP_MILLIS).toInt() - 1,
                    modifier = Modifier.semantics { contentDescription = "Sync offset in milliseconds" },
                )
                if (playing) {
                    Text(
                        text = "Takes effect the next time this speaker connects.",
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
    // Lands on the item, not on the column: the slider below it is a sibling,
    // and a click target over the slider would fight it.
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
            // The card under it already carries the colour; an opaque list item
            // would paint over the group's tint.
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            leadingContent = {
                // Reserved even when empty, so a row without a glyph still
                // starts its name where the others do.
                Box(Modifier.size(GLYPH_WIDTH), contentAlignment = Alignment.Center) {
                    leading?.invoke()
                }
            },
            headlineContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = name,
                        color = nameColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    nameBadge?.let {
                        Spacer(Modifier.width(8.dp))
                        // Weighted, so the badge is measured after the name and
                        // gives way to it rather than the other way round.
                        Box(Modifier.weight(1f, fill = false)) { it() }
                    }
                }
            },
            supportingContent = supporting,
            trailingContent = trailing ?: { Spacer(Modifier.width(BUTTON_SIZE)) },
        )
        // Below the item, not in its supporting slot: a slider is tall enough
        // that ListItem would centre the glyph and the button against it
        // instead of against the name.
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
    // False for a speaker that is not connected, where the level is a request
    // rather than a reading.
    active: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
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
        modifier = modifier.semantics { contentDescription = description },
    )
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
        intent == RowIntent.RETRY -> "Did not answer. Turn it on to try again."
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

/** How long a failed receiver keeps its row before it clears itself. */
private const val FAILURE_LINGER_SECONDS = 15

private const val OFFSET_RANGE_MILLIS = 1000f
private const val OFFSET_STEP_MILLIS = 10f

/** The M3 icon-button container, for the rows that hold a placeholder instead. */
private val BUTTON_SIZE = 40.dp

/** The receiver drawables are drawn for a 24 box; anything larger upscales them. */
private val GLYPH_WIDTH = 24.dp
