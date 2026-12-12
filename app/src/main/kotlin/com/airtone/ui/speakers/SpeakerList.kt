package com.airtone.ui.speakers

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.airtone.R
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.streaming.StreamingController
import com.airtone.ui.Segments
import com.airtone.ui.theme.LocalLook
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
    val playing = session.activeReceivers.map { mergeWithDiscovered(it, receivers) }
    val refused = session.failedReceivers.map { mergeWithDiscovered(it, receivers) }
    val others = receivers.filter { candidate -> session.receivers.none { it.receiver.sameSpeakerAs(candidate) } }

    // Failures clear themselves. Timed here, so scrolling a row away doesn't
    // restart its clock; pause while a prompt or sheet is open over the list.
    session.failedReceivers.forEach { status ->
        key(status.receiver.id) {
            LaunchedEffect(status.receiver.id, status.stage, controls.overlayOpen) {
                if (controls.overlayOpen) return@LaunchedEffect
                delay(FAILURE_LINGER_SECONDS * 1000L)
                controls.onDismissFailure(status.receiver.id, status.stage as ReceiverStatus.Stage.Failed)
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

        if (!session.isActive) {
            controls.groups.forEach { (name, ids) ->
                item(key = "group:$name") { SavedGroup(name, ids, receivers, controls) }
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
internal fun DrawScope.glow(color: Color, shape: Shape, area: Size = size, spread: Dp = 14.dp) {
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
private fun mergeWithDiscovered(member: ReceiverStatus, receivers: List<Receiver>): Receiver {
    val discovered = receivers.firstOrNull { it.sameSpeakerAs(member.receiver) } ?: return member.receiver
    return member.forSelection(discovered)
}

/** One speaker's card on its own, as the list draws it. */
@Composable
internal fun SpeakerPreview(receiver: Receiver, controls: SpeakerControls) {
    SpeakerCard(playing = controls.session.statusFor(receiver)?.isLive == true) {
        SpeakerRow(receiver, controls)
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
            key(receiver.id) { row(receiver) }
        }
        if (controls.prolongedSilence) {
            Text(
                "No audio detected. Start playback or check the selected app. Some apps block recording.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(16.dp),
            )
        }
        if (groupLevel != null && controls.session.streamingReceivers.size == playing.size) {
            key(playing.map { it.id }) { SaveGroup(playing, controls) }
        }
    }
}

@Composable
private fun Separator() {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

private const val FAILURE_LINGER_SECONDS = 15
