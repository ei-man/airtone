package com.airtone.ui.speakers

import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.airtone.R
import com.airtone.ui.theme.ChipStyle
import com.airtone.ui.theme.LocalLook
import com.airtone.ui.theme.Look
import com.airtone.ui.theme.SliderStyle
import com.airtone.ui.theme.lookSwitchColors
import com.airtone.model.AirPlayVolume
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionState
import com.airtone.streaming.StreamingController
import com.airtone.ui.Segments
import com.airtone.ui.iconRes
import java.util.Locale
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
    // From the session: a speaker that stops advertising mid-stream still plays.
    // The discovered copy where there is one, so a rename shows at once.
    val playing = session.activeReceivers.map { mergeWithDiscovered(it.receiver, receivers) }
    val refused = session.failedReceivers.map { mergeWithDiscovered(it.receiver, receivers) }
    val others = receivers.filter { candidate -> session.receivers.none { it.receiver.sameSpeakerAs(candidate) } }

    // Failures clear themselves. Timed here, so scrolling a row away doesn't
    // restart its clock; pause while a prompt or sheet is open over the list.
    session.failedReceivers.forEach { status ->
        key(status.receiver.id) {
            LaunchedEffect(status.receiver.id, status.stage, controls.overlayOpen) {
                if (controls.overlayOpen) return@LaunchedEffect
                delay(FAILURE_LINGER_SECONDS * 1000L)
                controls.onRemove(status.receiver.id)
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
                    groupLevel = StreamingController.groupLevel(session, controls.volumeLevels)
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
    val look = LocalLook.current
    val shape = look.cardShape
    val glow = look.glow?.takeIf { playing }
    val shadow = look.cardShadow
    val edge = if (playing) look.activeEdge else look.cardEdge
    val scheme = if (playing) look.active else MaterialTheme.colorScheme
    MaterialTheme(colorScheme = scheme) {
        CompositionLocalProvider(LocalContentColor provides scheme.onSurface) {
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .then(if (glow != null) Modifier.drawBehind { glow(glow, shape) } else Modifier)
                    .then(if (shadow != null) Modifier.shadow(6.dp, shape, ambientColor = shadow, spotColor = shadow) else Modifier)
                    .clip(shape)
                    .background(if (playing) look.activeFill else SolidColor(look.card))
                    .then(if (edge != null) Modifier.border(if (playing) 1.5.dp else 1.dp, edge, shape) else Modifier),
                content = content,
            )
        }
    }
}

/** A soft halo of [color] round [shape] at [area], drawn as fading rings. */
private fun DrawScope.glow(color: Color, shape: Shape, area: Size = size, spread: Dp = 14.dp) {
    val steps = 10
    for (i in steps downTo 1) {
        val grow = spread.toPx() * i / steps
        val fade = (1f - i.toFloat() / steps).let { it * it }
        val outline = shape.createOutline(
            Size(area.width + 2 * grow, area.height + 2 * grow),
            layoutDirection,
            this,
        )
        translate(-grow, -grow) {
            drawOutline(outline, color.copy(alpha = color.alpha * fade * 0.35f))
        }
    }
}

/** Uses live address/name from discovery while keeping the protocol running in [member]. */
private fun mergeWithDiscovered(member: Receiver, receivers: List<Receiver>): Receiver {
    val discovered = receivers.firstOrNull { it.sameSpeakerAs(member) } ?: return member
    val activeProtocol = member.preferredProtocol ?: member.protocol
    return if (activeProtocol in discovered.protocols) discovered.withProtocol(activeProtocol) else discovered
}

/** One speaker's card on its own, as the list draws it. */
@Composable
internal fun SpeakerPreview(receiver: Receiver, controls: SpeakerControls) {
    SpeakerCard(playing = controls.session.statusFor(receiver)?.isLive == true) {
        SpeakerRow(receiver, controls)
    }
}

/** What switching this row on would do, once it is not already on. */
private enum class RowIntent {
    START,
    RETRY,
    /** Another device has it: playing here would take it back, which is the user's call. */
    TAKE_BACK,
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

    val failure = status?.stage as? ReceiverStatus.Stage.Failed
        ?: (session as? SessionState.Failed)?.takeIf { it.receiver?.sameSpeakerAs(receiver) == true }?.failure
    return when {
        failure?.needsPassword == true -> RowIntent.PASSWORD
        failure?.isBusy == true -> RowIntent.TAKE_BACK
        failure != null -> RowIntent.RETRY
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
    SpeakerCard(
        playing = true,
        modifier = Modifier.testTag("speaker_group"),
    ) {
        val scheme = MaterialTheme.colorScheme
        if (groupLevel != null) {
            SpeakerListItem(
                name = "All speakers",
                nameColor = scheme.primary,
                leading = {
                    Icon(
                        painter = painterResource(R.drawable.ic_receiver_group),
                        contentDescription = null,
                        tint = scheme.primary,
                        modifier = Modifier.size(GLYPH_WIDTH),
                    )
                },
                supporting = {
                    Segments(
                        options = listOf(true, false),
                        selected = controls.scaleVolume,
                        label = { if (it) "Keep balance" else "Same level" },
                        tag = { if (it) "volume_keep_balance" else "volume_same_level" },
                        onSelect = controls.onScaleVolumeChange,
                        compact = true,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                },
                slider = {
                    VolumeSlider(
                        level = groupLevel,
                        description = "Volume for all speakers",
                        onChange = { controls.onGroupVolumeChange(it, controls.scaleVolume) },
                        modifier = Modifier.testTag("group_volume"),
                    )
                },
                trailing = {
                    // Always on: the panel exists only while playing. Stops all.
                    PlaySwitch(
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

@Composable
private fun Separator() {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun SpeakerRow(receiver: Receiver, controls: SpeakerControls) {
    val scheme = MaterialTheme.colorScheme
    val session = controls.session
    val status = session.statusFor(receiver)
    val intent = intentFor(receiver, status, session)
    // A receiver at another rate can't join, but plays on its own.
    val groupSampleRate = (session as? SessionState.Active)?.sampleRate
    val compatible = groupSampleRate == null || receiver.canStreamAt(groupSampleRate)
    val member = status?.isLive == true

    // The row and its switch are one gesture. Adding a failed receiver retries it.
    val toggle = {
        when {
            member -> controls.onRemove(status.receiver.id)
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

    var editing by rememberSaveable { mutableStateOf(false) }
    if (editing) {
        SpeakerSheet(receiver = receiver, controls = controls, onDismiss = { editing = false })
    }

    val subtitle = subtitleFor(
        receiver = receiver,
        status = status,
        session = session,
        intent = intent,
        compatible = compatible,
        showTechnicalDetails = controls.showTechnicalDetails,
        now = rememberClock(ticking = (status?.stage as? ReceiverStatus.Stage.Reconnecting)?.givesUpAt != null),
    )
    // Taken over isn't an error: another device has it.
    val sessionFailed = (session as? SessionState.Failed)?.takeIf { it.receiver?.sameSpeakerAs(receiver) == true }?.failure
    val failed = (status?.stage as? ReceiverStatus.Stage.Failed)?.isBusy == false ||
        intent == RowIntent.RETRY ||
        (sessionFailed != null && !sessionFailed.isBusy)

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
                        status != null && !member || !receiver.isSupported ||
                            (sessionFailed != null && !sessionFailed.isBusy) -> scheme.error
                        else -> scheme.onSurfaceVariant
                    },
                    // A failure says what to do, so it isn't cut short.
                    maxLines = if (failed) 3 else 1,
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
                )
            }
        } else {
            null
        },
        nameBadge = if (receiver.requiresPassword) {
            {
                Spacer(Modifier.width(8.dp))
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
                ProtocolLabel(receiver)
                IconButton(
                    onClick = { editing = true },
                    modifier = Modifier.size(40.dp).testTag("speaker_settings"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.MoreVert,
                        contentDescription = "Settings for ${receiver.displayName}",
                        tint = scheme.onSurfaceVariant,
                    )
                }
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
                    PlaySwitch(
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

/** The protocol a speaker plays over; chosen in its [SpeakerSheet]. */
@Composable
private fun ProtocolLabel(receiver: Receiver) {
    val scheme = MaterialTheme.colorScheme
    val look = LocalLook.current
    val caps = look.chip == ChipStyle.TEXT
    Surface(
        shape = if (look.material) MaterialTheme.shapes.small else CircleShape,
        color = if (look.chip == ChipStyle.FILLED) scheme.secondaryContainer else Color.Transparent,
        contentColor = scheme.onSecondaryContainer,
        border = if (look.chip == ChipStyle.OUTLINED) BorderStroke(1.5.dp, scheme.onSecondaryContainer) else null,
    ) {
        Text(
            text = if (caps) receiver.protocol.label.uppercase() else receiver.protocol.label,
            style = MaterialTheme.typography.labelSmall.let { if (caps) it.copy(letterSpacing = 1.sp) else it },
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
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

// Slider's thumb and track slots.
@OptIn(ExperimentalMaterial3Api::class)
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
        val look = LocalLook.current
        if (look.material) {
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
        } else {
            Slider(
                value = level.toFloat(),
                onValueChange = { onChange(it.roundToInt()) },
                valueRange = 0f..100f,
                thumb = { LookThumb(look, active) },
                track = { state -> LookTrack(look, active, state.value / 100f) },
                modifier = Modifier.weight(1f).semantics { contentDescription = description },
            )
        }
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

/** The switch on each row; stock, in the look's colours. */
@Composable
private fun PlaySwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val glow = LocalLook.current.glow?.takeIf { checked }
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        colors = lookSwitchColors(),
        modifier = modifier.then(
            if (glow == null) {
                Modifier
            } else {
                Modifier.drawBehind {
                    val track = Size(SWITCH_WIDTH.toPx(), 32.dp.toPx())
                    translate((size.width - track.width) / 2, (size.height - track.height) / 2) {
                        glow(glow, CircleShape, track, spread = 10.dp)
                    }
                }
            },
        ),
    )
}

@Composable
private fun LookThumb(look: Look, active: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val color = if (active) scheme.tertiary else scheme.onSurfaceVariant
    when (look.slider) {
        SliderStyle.BAR -> Spacer(Modifier.size(width = 0.dp, height = 20.dp))
        SliderStyle.ROUND -> Box(
            Modifier
                .size(20.dp)
                .then(if (active) Modifier.drawBehind { drawCircle(color.copy(alpha = 0.25f), radius = size.minDimension / 2 + 5.dp.toPx()) } else Modifier)
                .background(color, CircleShape),
        )
        SliderStyle.THIN -> Box(
            Modifier
                .size(22.dp)
                .then(
                    if (active) {
                        Modifier
                            .drawBehind { drawCircle(color.copy(alpha = 0.25f), radius = size.minDimension / 2 + 4.dp.toPx()) }
                            .background(color, CircleShape)
                    } else {
                        Modifier
                            .shadow(2.dp, CircleShape)
                            .background(scheme.surfaceContainer, CircleShape)
                            .border(2.dp, scheme.outline, CircleShape)
                    },
                ),
        )
    }
}

@Composable
private fun LookTrack(look: Look, active: Boolean, fraction: Float) {
    val scheme = MaterialTheme.colorScheme
    val height = when (look.slider) {
        SliderStyle.ROUND -> 8.dp
        SliderStyle.THIN -> 4.dp
        SliderStyle.BAR -> 14.dp
    }
    val fill = if (active) look.sliderFill ?: SolidColor(scheme.primary) else SolidColor(scheme.outline)
    val glow = look.glow?.takeIf { active }
    Canvas(Modifier.fillMaxWidth().height(height)) {
        val corner = CornerRadius(if (look.slider == SliderStyle.BAR) 3.dp.toPx() else size.height / 2)
        drawRoundRect(scheme.surfaceVariant, cornerRadius = corner)
        val filled = Size(size.width * fraction.coerceIn(0f, 1f), size.height)
        if (glow != null) glow(glow, CircleShape, filled, spread = 8.dp)
        drawRoundRect(fill, size = filled, cornerRadius = corner)
    }
}

private fun subtitleFor(
    receiver: Receiver,
    status: ReceiverStatus?,
    session: SessionState,
    intent: RowIntent,
    compatible: Boolean,
    showTechnicalDetails: Boolean,
    now: Long,
): String? {
    val caps = receiver.capabilities
    val sessionFailed = (session as? SessionState.Failed)
        ?.takeIf { it.receiver?.sameSpeakerAs(receiver) == true }
        ?.failure
    val state = when {
        !receiver.isSupported -> receiver.unsupportedReason
        status != null -> memberWord(status, now)
        sessionFailed != null -> sessionFailed.message
        intent == RowIntent.PASSWORD -> "Needs a password"
        intent == RowIntent.RETRY -> "Didn't connect. Turn it on to try again."
        intent == RowIntent.TAKE_BACK -> "Playing from another device. Tap to play here."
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

private fun memberWord(status: ReceiverStatus, now: Long): String? = when (val stage = status.stage) {
    is ReceiverStatus.Stage.Streaming -> null
    is ReceiverStatus.Stage.Connecting -> "Connecting…"
    is ReceiverStatus.Stage.Reconnecting -> stage.givesUpAt
        ?.let { "Reconnecting… ${timeLeft(it - now)} left" }
        ?: "Reconnecting…"
    is ReceiverStatus.Stage.Failed -> stage.message
}

/** "1:24", rounded up so it never reads 0:00 while still trying. */
private fun timeLeft(millis: Long): String {
    val seconds = ((millis + 999) / 1000).coerceAtLeast(1)
    val hours = seconds / 3600
    val minutes = seconds % 3600 / 60
    val rest = seconds % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, rest)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, rest)
    }
}

/** The `elapsedRealtime` clock, ticking each second while [ticking]. */
@Composable
private fun rememberClock(ticking: Boolean): Long {
    val now by produceState(SystemClock.elapsedRealtime(), ticking) {
        value = SystemClock.elapsedRealtime()
        while (ticking) {
            delay(1000)
            value = SystemClock.elapsedRealtime()
        }
    }
    return now
}

private const val FAILURE_LINGER_SECONDS = 15

/** The M3 icon-button container, for the rows that hold a placeholder instead. */
private val BUTTON_SIZE = 40.dp

/** The M3 switch, for the button centred under it. */
private val SWITCH_WIDTH = 52.dp

/** The receiver drawables are drawn for 24 dp. */
private val GLYPH_WIDTH = 24.dp
