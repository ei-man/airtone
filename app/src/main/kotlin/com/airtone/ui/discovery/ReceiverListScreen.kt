package com.airtone.ui.discovery

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.airtone.R
import com.airtone.model.AirPlayVolume
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionState
import com.airtone.ui.iconRes
import com.airtone.volumekeys.VolumeKeyInterception
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiverListScreen(
    state: DiscoveryUiState,
    sessionState: SessionState,
    volumeLevels: Map<String, Int>,
    showTechnicalDetails: Boolean,
    onVolumeChange: (String, Int) -> Unit,
    onGroupVolumeChange: (Int, Boolean) -> Unit,
    onReceiverClick: (Receiver) -> Unit,
    onPlay: (Receiver) -> Unit,
    onAdd: (Receiver) -> Unit,
    onRemove: (String) -> Unit,
    onStop: () -> Unit,
    onEnterPassword: (Receiver) -> Unit,
    scaleVolume: Boolean,
    onScaleVolumeChange: (Boolean) -> Unit,
    onSettings: () -> Unit,
    onShowStats: () -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                title = { Text("Speakers") },
                scrollBehavior = scrollBehavior,
                actions = {
                    if (showTechnicalDetails && sessionState.streamingReceivers.isNotEmpty()) {
                        TextButton(
                            onClick = onShowStats,
                            modifier = Modifier.testTag("stats_button"),
                        ) { Text("Stats") }
                    }
                    IconButton(onClick = onSettings) {
                        Icon(Icons.Outlined.Settings, contentDescription = "Settings")
                    }
                },
            )
        },
        bottomBar = { VolumeKeyTip(visible = sessionState.streamingReceivers.isNotEmpty()) },
    ) { insets ->
        Column(Modifier.fillMaxSize().padding(insets)) {
            if (state is DiscoveryUiState.Receivers && state.receivers.isNotEmpty()) {
                StatusLine(session = sessionState)
            }

            Box(Modifier.fillMaxSize()) {
                when (state) {
                    is DiscoveryUiState.Starting ->
                        CenteredMessage("Looking for speakers…", busy = true)

                    is DiscoveryUiState.Failed -> CenteredMessage(state.message, busy = false)

                    is DiscoveryUiState.Receivers -> if (state.receivers.isEmpty()) {
                        EmptyState()
                    } else {
                        ReceiverList(
                            receivers = state.receivers,
                            session = sessionState,
                            volumeLevels = volumeLevels,
                            showTechnicalDetails = showTechnicalDetails,
                            onVolumeChange = onVolumeChange,
                            onGroupVolumeChange = onGroupVolumeChange,
                            scaleVolume = scaleVolume,
                            onScaleVolumeChange = onScaleVolumeChange,
                            onReceiverClick = onReceiverClick,
                            onPlay = onPlay,
                            onAdd = onAdd,
                            onRemove = onRemove,
                            onStop = onStop,
                            onEnterPassword = onEnterPassword,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusLine(session: SessionState) {
    val failure = session as? SessionState.Failed
    val volumeHint = "You can set the volume before starting the stream to a speaker."
    Text(
        text = when {
            failure != null -> failure.message
            session.isActive ->
                "Turn on a speaker to add it, or tap one to move the audio. $volumeHint"
            else -> "Tap a speaker to stream to it. $volumeHint"
        },
        style = MaterialTheme.typography.bodyMedium,
        color = if (failure != null) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
            .testTag("list_instruction"),
    )
}

@Composable
private fun ReceiverList(
    receivers: List<Receiver>,
    session: SessionState,
    volumeLevels: Map<String, Int>,
    showTechnicalDetails: Boolean,
    onVolumeChange: (String, Int) -> Unit,
    onGroupVolumeChange: (Int, Boolean) -> Unit,
    scaleVolume: Boolean,
    onScaleVolumeChange: (Boolean) -> Unit,
    onReceiverClick: (Receiver) -> Unit,
    onPlay: (Receiver) -> Unit,
    onAdd: (Receiver) -> Unit,
    onRemove: (String) -> Unit,
    onStop: () -> Unit,
    onEnterPassword: (Receiver) -> Unit,
) {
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
                onRemove(receiver.id)
            }
        }
    }

    LazyColumn(
        modifier = Modifier.testTag("receiver_list"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val row: @Composable (Receiver) -> Unit = { receiver ->
            val status = session.statusFor(receiver.id)
            val intent = intentFor(receiver, status, session)
            ReceiverRow(
                receiver = receiver,
                status = status,
                intent = intent,
                groupSampleRate = (session as? SessionState.Active)?.sampleRate,
                level = volumeLevels[receiver.id],
                showTechnicalDetails = showTechnicalDetails,
                sessionLive = session.isActive,
                onClick = {
                    when (intent) {
                        RowIntent.PASSWORD -> onEnterPassword(receiver)
                        // Adding a failed receiver replaces its link, so a
                        // retry needs no API of its own.
                        RowIntent.RETRY -> if (session.isActive) onAdd(receiver) else onPlay(receiver)
                        RowIntent.PLAY, RowIntent.MOVE -> onPlay(receiver)
                        RowIntent.NONE -> Unit
                    }
                },
                onAdd = { onAdd(receiver) },
                onVolumeChange = { level -> onVolumeChange(receiver.id, level) },
                onRemove = { onRemove(receiver.id) },
                onInspect = { onReceiverClick(receiver) },
            )
        }

        if (playing.isNotEmpty()) {
            item(key = "playing") {
                PlayingPanel(
                    playing = playing,
                    groupLevel = groupLevel(session, volumeLevels).takeIf { playing.size > 1 },
                    scaleVolume = scaleVolume,
                    onScaleVolumeChange = onScaleVolumeChange,
                    onGroupVolumeChange = onGroupVolumeChange,
                    onStop = onStop,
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

private enum class RowIntent {
    PLAY,
    MOVE,
    RETRY,
    PASSWORD,
    NONE,
    ;

    fun label(receiver: Receiver): String? = when (this) {
        PLAY -> "Play to ${receiver.displayName}"
        MOVE -> "Move the audio to ${receiver.displayName}"
        RETRY -> "Try ${receiver.displayName} again"
        PASSWORD -> "Enter the password for ${receiver.displayName}"
        NONE -> null
    }
}

private fun intentFor(
    receiver: Receiver,
    status: ReceiverStatus?,
    session: SessionState,
): RowIntent {
    val caps = receiver.capabilities
    val groupRate = (session as? SessionState.Active)?.sampleRate
    if (!caps.isSupported || (groupRate != null && caps.sampleRate != groupRate)) return RowIntent.NONE

    val failedLink = status?.stage as? ReceiverStatus.Stage.Failed
    val failedSession = (session as? SessionState.Failed)?.takeIf { it.receiver?.id == receiver.id }
    return when {
        failedLink?.needsPassword == true || failedSession?.needsPassword == true ->
            RowIntent.PASSWORD

        failedLink != null || failedSession != null -> RowIntent.RETRY
        status != null -> RowIntent.NONE
        session.isActive -> RowIntent.MOVE
        else -> RowIntent.PLAY
    }
}

@Composable
private fun PlayingPanel(
    playing: List<Receiver>,
    groupLevel: Int?,
    scaleVolume: Boolean,
    onScaleVolumeChange: (Boolean) -> Unit,
    onGroupVolumeChange: (Int, Boolean) -> Unit,
    onStop: () -> Unit,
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
                // the slider row it cost the group slider a third of its length.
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
                            onChange = { onGroupVolumeChange(it, scaleVolume) },
                            modifier = Modifier.weight(1f).testTag("group_volume"),
                        )
                        Spacer(Modifier.width(8.dp))
                        // selected is fixed: the label says which mode it is in,
                        // so the chip must not also change colour under it.
                        FilterChip(
                            selected = true,
                            onClick = { onScaleVolumeChange(!scaleVolume) },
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
                                        text = if (scaleVolume) "Different" else "Same",
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                    )
                                }
                            },
                            modifier = Modifier
                                .testTag("scale_volume")
                                .semantics {
                                    contentDescription = if (scaleVolume) {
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
                        onCheckedChange = { onStop() },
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

/** The mean of the live levels; [StreamingController.setGroupVolume] moves them by the delta. */
private fun groupLevel(session: SessionState, levels: Map<String, Int>): Int {
    val live = session.activeReceivers.mapNotNull { levels[it.receiver.id] }
    return if (live.isEmpty()) 0 else live.average().roundToInt()
}

@Composable
private fun ReceiverRow(
    receiver: Receiver,
    status: ReceiverStatus?,
    intent: RowIntent,
    sessionLive: Boolean,
    groupSampleRate: Int?,
    level: Int?,
    showTechnicalDetails: Boolean,
    onClick: () -> Unit,
    onVolumeChange: (Int) -> Unit,
    onAdd: () -> Unit,
    onRemove: () -> Unit,
    onInspect: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val caps = receiver.capabilities
    // One resampler and one packet for the group, so a receiver at another
    // rate cannot join this session — playable on its own, though.
    val compatible = groupSampleRate == null || caps.sampleRate == groupSampleRate
    val member = status?.isLive == true

    val subtitle = subtitleFor(
        receiver = receiver,
        status = status,
        intent = intent,
        compatible = compatible,
        showTechnicalDetails = showTechnicalDetails,
    )

    SpeakerListItem(
        itemModifier = Modifier
            .clickable(enabled = intent != RowIntent.NONE, onClick = onClick)
            .semantics {
                intent.label(receiver)?.let { onClick(label = it, action = null) }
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
                        status != null && !member || !caps.isSupported -> scheme.error
                        else -> scheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        slider = if (caps.isSupported) {
            {
                VolumeSlider(
                    level = level ?: AirPlayVolume.DEFAULT_LEVEL,
                    description = "Volume for ${receiver.displayName}",
                    onChange = onVolumeChange,
                    active = member,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            null
        },
        nameBadge = if (caps.requiresPassword) {
            {
                Icon(
                    imageVector = Icons.Outlined.Lock,
                    contentDescription = "Password required",
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        } else {
            null
        },
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (showTechnicalDetails) {
                    IconButton(onClick = onInspect) {
                        Icon(
                            imageVector = Icons.Outlined.Info,
                            contentDescription = "Details for ${receiver.displayName}",
                            tint = scheme.onSurfaceVariant,
                        )
                    }
                }
                when {
                    !caps.isSupported -> Box(
                        modifier = Modifier.size(BUTTON_SIZE),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Warning,
                            contentDescription = "Cannot be used",
                            tint = scheme.error,
                        )
                    }

                    sessionLive -> Switch(
                        checked = member,
                        onCheckedChange = {
                            when {
                                member -> onRemove()
                                // A failed row switched back on is a retry, and
                                // one that wants a password asks for it first.
                                intent == RowIntent.RETRY ||
                                    intent == RowIntent.PASSWORD -> onClick()

                                else -> onAdd()
                            }
                        },
                        enabled = member || intent != RowIntent.NONE,
                        modifier = Modifier.semantics {
                            contentDescription = if (member) {
                                "Stop playing to ${receiver.displayName}"
                            } else {
                                "Also play on ${receiver.displayName}"
                            }
                        },
                    )

                    intent != RowIntent.NONE -> FilledTonalIconButton(onClick = onClick) {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = intent.label(receiver),
                        )
                    }

                    else -> Spacer(Modifier.width(BUTTON_SIZE))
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

/** Compiles away in the Play build, taking the bottom bar with it. */
@Composable
private fun VolumeKeyTip(visible: Boolean) {
    if (!VolumeKeyInterception.isSupported || !visible) return

    val context = LocalContext.current
    var enabled by remember { mutableStateOf(VolumeKeyInterception.isEnabled(context)) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                enabled = VolumeKeyInterception.isEnabled(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (enabled) return

    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)
                .testTag("volume_key_tip"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Let the volume keys work from any app",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = { VolumeKeyInterception.settingsIntent()?.let(context::startActivity) },
            ) {
                Text("Set up")
            }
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
        !caps.isSupported -> caps.unsupportedReason
        status != null -> memberWord(status)
        intent == RowIntent.PASSWORD -> "Needs a password"
        intent == RowIntent.RETRY -> "Did not answer. Tap to try again."
        !compatible -> "Cannot play at the same time as the others"
        caps.requiresPassword -> "Needs a password"
        else -> null
    }
    if (!showTechnicalDetails) return state

    val format = buildString {
        append(caps.preferredCodec?.displayName ?: "No lossless format")
        append(" · ")
        append("${caps.sampleRate / 1000f} kHz")
        append(" · ")
        append(if (caps.channels == 2) "Stereo" else "${caps.channels} ch")
    }
    return if (state == null) format else "$state · $format"
}

private fun memberWord(status: ReceiverStatus): String? = when (val stage = status.stage) {
    is ReceiverStatus.Stage.Streaming -> null
    is ReceiverStatus.Stage.Connecting -> "Connecting…"
    is ReceiverStatus.Stage.Reconnecting -> "Reconnecting…"
    is ReceiverStatus.Stage.Failed -> stage.message
}

@Composable
private fun EmptyState() {
    var patient by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        delay(SEARCH_PATIENCE_SECONDS * 1000L)
        patient = false
    }

    if (patient) {
        CenteredMessage("Looking for speakers…", busy = true)
    } else {
        CenteredMessage(
            message = "No speakers found.\n\n" +
                "Check the speaker is switched on, and that this phone is on " +
                "the same Wi-Fi network as it.\n\n" +
                "AirTone keeps looking, so one will appear here as soon as it " +
                "is reachable.",
            busy = false,
        )
    }
}

@Composable
private fun CenteredMessage(message: String, busy: Boolean) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (busy) {
            CircularProgressIndicator()
            Spacer(Modifier.size(16.dp))
        }
        Text(
            text = message,
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("discovery_message"),
        )
    }
}

private const val SEARCH_PATIENCE_SECONDS = 20

/** How long a failed receiver keeps its row before it clears itself. */
private const val FAILURE_LINGER_SECONDS = 15

/** The M3 icon-button container, for the rows that hold a placeholder instead. */
private val BUTTON_SIZE = 40.dp

/** The receiver drawables are drawn for a 24 box; anything larger upscales them. */
private val GLYPH_WIDTH = 24.dp
