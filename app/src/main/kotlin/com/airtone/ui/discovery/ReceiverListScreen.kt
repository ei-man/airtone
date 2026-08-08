package com.airtone.ui.discovery

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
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
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Speakers") },
                actions = {
                    if (showTechnicalDetails && sessionState.streamingReceivers.isNotEmpty()) {
                        TextButton(
                            onClick = onShowStats,
                            modifier = Modifier.testTag("stats_button"),
                        ) { Text("Stats") }
                    }
                    IconButton(onClick = onSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings")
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
    Text(
        text = when {
            failure != null -> failure.message
            session.isActive -> "Tap + on another speaker to stream to several at once"
            else -> "Select a speaker to stream to"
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
                color = MaterialTheme.colorScheme.surfaceContainer,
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
    color: Color,
    border: BorderStroke?,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(SURFACE_CORNER),
        color = color,
        border = border,
    ) {
        Column(content = content)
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
    SpeakerCard(
        color = scheme.surfaceContainer,
        border = BorderStroke(1.dp, scheme.primary),
        modifier = Modifier.testTag("speaker_group"),
    ) {
        if (groupLevel != null) {
            RowFrame(
                name = "Active",
                nameColor = scheme.primary,
                leading = {
                    Icon(
                        painter = painterResource(R.drawable.ic_receiver_group),
                        contentDescription = null,
                        tint = scheme.primary,
                        modifier = Modifier.size(GLYPH_WIDTH),
                    )
                },
                nameBadge = {
                    // selected is fixed: the label says which mode it is in,
                    // so the chip must not also change colour under it.
                    FilterChip(
                        selected = true,
                        onClick = { onScaleVolumeChange(!scaleVolume) },
                        label = {
                            Text(
                                text = if (scaleVolume) {
                                    "Scaling volume control"
                                } else {
                                    "Absolute volume control"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        modifier = Modifier.testTag("scale_volume"),
                    )
                },
                slider = {
                    VolumeSlider(
                        level = groupLevel,
                        description = "Volume for all speakers",
                        onChange = { onGroupVolumeChange(it, scaleVolume) },
                        modifier = Modifier.weight(1f).testTag("group_volume"),
                    )
                },
                trailing = {
                    FilledTonalIconButton(
                        onClick = onStop,
                        modifier = Modifier.size(BUTTON_SIZE).testTag("stop_all"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Stop playing to all speakers",
                            modifier = Modifier.size(BUTTON_GLYPH),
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

    RowFrame(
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
        nameModifier = Modifier
            .clickable(enabled = intent != RowIntent.NONE, onClick = onClick)
            .semantics {
                intent.label(receiver)?.let { onClick(label = it, action = null) }
            },
        supporting = subtitle?.let {
            {
                Text(
                    text = it,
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
                    level = level ?: UNKNOWN_LEVEL,
                    description = "Volume for ${receiver.displayName}",
                    onChange = onVolumeChange,
                    active = member,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            null
        },
        nameBadge = if (caps.requiresPassword) {
            {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = "Password required",
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        } else {
            null
        },
        trailing = {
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
                !caps.isSupported -> Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = "Cannot be used",
                    tint = scheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )

                status != null -> FilledTonalIconButton(
                    onClick = onRemove,
                    modifier = Modifier.size(BUTTON_SIZE),
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = if (status.isLive) {
                            "Stop playing to ${receiver.displayName}"
                        } else {
                            "Remove ${receiver.displayName}"
                        },
                        modifier = Modifier.size(BUTTON_GLYPH),
                    )
                }

                intent != RowIntent.NONE -> FilledTonalIconButton(
                    onClick = if (sessionLive) onAdd else onClick,
                    modifier = Modifier.size(BUTTON_SIZE),
                ) {
                    Icon(
                        imageVector = if (sessionLive) Icons.Default.Add else Icons.Default.PlayArrow,
                        contentDescription = if (sessionLive) {
                            "Also play on ${receiver.displayName}"
                        } else {
                            intent.label(receiver)
                        },
                        modifier = Modifier.size(BUTTON_GLYPH),
                    )
                }

                else -> Spacer(Modifier.width(BUTTON_SIZE))
            }
        },
    )
}

@Composable
private fun RowFrame(
    name: String,
    nameColor: Color,
    nameModifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    nameBadge: (@Composable () -> Unit)? = null,
    supporting: (@Composable () -> Unit)? = null,
    slider: (@Composable RowScope.() -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = ROW_HEIGHT)
            .padding(start = ROW_START, end = 8.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            // The name and the line under it are one target, and the glyph
            // stands against both of them rather than against the name alone.
            Row(
                modifier = nameModifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Reserved even when empty, so a row without a glyph still
                // starts its name where the others do.
                Box(Modifier.size(GLYPH_WIDTH), contentAlignment = Alignment.Center) {
                    leading?.invoke()
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = name,
                            style = MaterialTheme.typography.titleLarge,
                            color = nameColor,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        nameBadge?.let {
                            Spacer(Modifier.width(8.dp))
                            // Weighted, so the badge is measured after the name
                            // and gives way to it rather than the other way
                            // round.
                            Box(Modifier.weight(1f, fill = false)) { it() }
                        }
                    }
                    Box(Modifier.heightIn(min = SUBTITLE_HEIGHT)) { supporting?.invoke() }
                }
            }
            if (slider != null) {
                Spacer(Modifier.height(2.dp))
                // Stops short of the button, which the name line above it does
                // not need to.
                Row(
                    modifier = Modifier.padding(end = SLIDER_END_GAP),
                    verticalAlignment = Alignment.CenterVertically,
                ) { slider() }
            }
        }
        Spacer(Modifier.width(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (trailing == null) Spacer(Modifier.width(BUTTON_SIZE)) else trailing()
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

/** RAOP cannot report a level without a session, so an unconnected speaker has none to show. */
private const val UNKNOWN_LEVEL = 50

private val ROW_HEIGHT = 96.dp
private val SUBTITLE_HEIGHT = 18.dp
private val SLIDER_END_GAP = 12.dp
private val BUTTON_SIZE = 56.dp
private val BUTTON_GLYPH = 28.dp
private val ROW_START = 12.dp
private val SURFACE_CORNER = 20.dp
private val GLYPH_WIDTH = 40.dp
