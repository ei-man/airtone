package com.airtone.ui.speakers

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.airtone.access.LocalAccess
import com.airtone.access.Tier
import com.airtone.model.SessionState
import com.airtone.R
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.streaming.StreamingController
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
    val access = LocalAccess.current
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

    var showHidden by rememberSaveable { mutableStateOf(false) }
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

        if (access.trialAvailable && access.owned == Tier.FREE && playing.size == 1 &&
            others.any { it.isSupported && session.compatibleWith(it) }
        ) {
            item {
                Text(
                    "Add a second speaker to try everything free for 7 days. No automatic charge.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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
        if (controls.hidden.isNotEmpty()) {
            item(key = "hidden") {
                TextButton(onClick = { showHidden = !showHidden }, modifier = Modifier.fillMaxWidth()) {
                    Text("Hidden (${controls.hidden.size})")
                    Icon(Icons.Filled.ArrowDropDown, if (showHidden) "Collapse" else "Expand",
                        Modifier.rotate(if (showHidden) 180f else 0f))
                }
            }
            if (showHidden) {
                items(controls.hidden.keys.toList(), key = { "hidden:$it" }) { id ->
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(controls.hidden.getValue(id), Modifier.weight(1f))
                        TextButton(onClick = { controls.onUnhide(id) }) { Text("Unhide") }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SharingStatus(controls: SpeakerControls, modifier: Modifier = Modifier) {
    val waiting = controls.session as? SessionState.Sharing ?: return
    val end = waiting.untilElapsedMillis
    val now = rememberClock(end != null)
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Screen sharing active" + (end?.let { " · ${timeLeft(it - now)}" } ?: ""), Modifier.weight(1f))
        TextButton(onClick = controls.onStop) { Text("Stop now") }
    }
}

@Composable
internal fun SpeakerCard(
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
        val group = controls.groupFor(playing)
        if (groupLevel != null) {
            SpeakerListItem(
                name = group ?: "All speakers",
                nameColor = scheme.primary,
                leading = {
                    Icon(
                        painter = painterResource(R.drawable.ic_receiver_group),
                        contentDescription = null,
                        tint = scheme.primary,
                        modifier = Modifier.size(GLYPH_WIDTH),
                    )
                },
                supporting = { VolumeMode(controls.scaleVolume, controls.onScaleVolumeChange) },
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
                        key(playing.map { it.id }, group) { GroupMenu(group, controls, playing) }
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
                    }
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
        if (group == null && groupLevel != null && controls.session.streamingReceivers.size == playing.size) {
            key(playing.map { it.id }) { SaveGroup(playing, controls) }
        }
    }
}

@Composable
private fun VolumeMode(scale: Boolean, onSelect: (Boolean) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    fun label(keepBalance: Boolean) = if (keepBalance) "Keep balance" else "Same level"

    Box {
        Row(
            Modifier.clickable(role = Role.DropdownList) { expanded = true }.heightIn(min = 40.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label(scale), style = MaterialTheme.typography.labelLarge)
            Icon(Icons.Filled.ArrowDropDown, contentDescription = null)
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            for (mode in listOf(true, false)) {
                DropdownMenuItem(
                    text = { Text(label(mode)) },
                    modifier = Modifier.semantics { selected = mode == scale },
                    onClick = {
                        expanded = false
                        if (mode != scale) onSelect(mode)
                    },
                )
            }
        }
    }
}

@Composable
private fun Separator() {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

private const val FAILURE_LINGER_SECONDS = 15
