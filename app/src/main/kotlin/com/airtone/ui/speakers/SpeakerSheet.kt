package com.airtone.ui.speakers

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.airtone.R
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import com.airtone.ui.AirToneSheet
import com.airtone.ui.Segments
import com.airtone.ui.SheetButtons
import com.airtone.ui.SheetHeading
import com.airtone.ui.SheetNote
import com.airtone.ui.iconRes
import kotlin.math.roundToInt

private enum class Page { MAIN, RENAME, OFFSET }

/**
 * One speaker's settings: its name, the protocol it plays over where it offers
 * two, the DLNA sync offset, and in Detailed mode its details.
 */
@Composable
internal fun SpeakerSheet(receiver: Receiver, controls: SpeakerControls, onDismiss: () -> Unit) {
    var page by rememberSaveable { mutableStateOf(Page.MAIN) }
    val inSession = controls.session.statusFor(receiver)?.isLive == true
    val savedOffset = receiver.savedValue(controls.dlnaOffsets) ?: 0
    // A swipe away mid-offset leaves the saved value playing, not the trial one.
    val dismiss = {
        if (page == Page.OFFSET && inSession) controls.onOffsetPreview(receiver.id, savedOffset)
        onDismiss()
    }

    AirToneSheet(onDismiss = dismiss) { close ->
        when (page) {
            Page.MAIN -> SpeakerSheetMain(
                receiver = receiver,
                controls = controls,
                inSession = inSession,
                offset = savedOffset,
                onRename = { page = Page.RENAME },
                onOffset = { page = Page.OFFSET },
                onInspect = controls.onInspect?.takeIf { controls.showTechnicalDetails }?.let { inspect ->
                    { close { onDismiss(); inspect(receiver) } }
                },
                onDone = { close(onDismiss) },
            )

            Page.RENAME -> RenameSheetContent(
                receiver = receiver,
                controls = controls,
                onSaved = { close(onDismiss) },
                onCancel = { page = Page.MAIN },
            )

            Page.OFFSET -> SyncOffsetContent(
                receiver = receiver,
                millis = savedOffset,
                inSession = inSession,
                playClicks = controls.playClicks.takeIf {
                    val streaming = controls.session.streamingReceivers
                    streaming.size > 1 && streaming.any { it.receiver.sameSpeakerAs(receiver) }
                },
                onPreview = { controls.onOffsetPreview(receiver.id, it) },
                onSave = {
                    if (inSession) controls.onOffsetPreview(receiver.id, it)
                    controls.onOffsetChange(receiver.id, it)
                    close(onDismiss)
                },
                onCancel = {
                    if (inSession) controls.onOffsetPreview(receiver.id, savedOffset)
                    page = Page.MAIN
                },
            )
        }
    }
}

/** The sheet's first page, without its window, which previews and render tests can't reach. */
@Composable
internal fun SpeakerSheetMain(
    receiver: Receiver,
    controls: SpeakerControls,
    inSession: Boolean,
    offset: Int,
    onRename: () -> Unit,
    onOffset: () -> Unit,
    onInspect: (() -> Unit)?,
    onDone: () -> Unit,
) {
    SheetHeading(receiver.kind.iconRes, receiver.displayName)

    PageRow(R.drawable.ic_line_edit, "Rename", null, onRename, Modifier.testTag("speaker_rename"))

    if (controls.onInspect != null && controls.session.statusFor(receiver) == null) {
        PageRow(
            R.drawable.ic_line_hide, "Hide speaker", null,
            onClick = { controls.onHide(receiver); onDone() },
            modifier = Modifier.testTag("speaker_hide"),
        )
    }

    if (receiver.protocols.size == 1) {
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            RowLabel(R.drawable.ic_line_airplay, "Connection")
            ProtocolLabel(receiver)
        }
    } else {
        Column(Modifier.padding(vertical = 10.dp)) {
            RowLabel(R.drawable.ic_line_airplay, "Connection")
            Spacer(Modifier.height(8.dp))
            Segments(
                options = receiver.protocols.toList(),
                selected = receiver.protocol,
                label = { it.label },
                tag = { "protocol_${it.name.lowercase()}" },
                onSelect = { controls.onProtocolChange(receiver, it) },
                enabled = !inSession || controls.session.streamingReceivers.any { it.receiver.sameSpeakerAs(receiver) },
            )
            if (inSession) {
                Spacer(Modifier.height(6.dp))
                SheetNote("Changing connection briefly interrupts this speaker.")
            }
        }
    }

    if (receiver.protocol == Protocol.DLNA) {
        PageRow(R.drawable.ic_line_sync, "Sync offset", "${offset.signed()} ms", onOffset, Modifier.testTag("speaker_offset"))
    }

    if (onInspect != null) {
        PageRow(R.drawable.ic_line_info, "Details", null, onInspect, Modifier.testTag("speaker_details"))
    }

    Spacer(Modifier.height(12.dp))
    SheetButtons(confirm = "Done", onConfirm = onDone)
}

@Composable
private fun RowLabel(icon: Int, title: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Icon(
            painterResource(icon),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Text(title, style = MaterialTheme.typography.bodyLarge)
    }
}

/** A row that opens a page of the sheet, with its current [value] beside it. */
@Composable
private fun PageRow(icon: Int, title: String, value: String?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f)) { RowLabel(icon, title) }
        if (value != null) {
            Text(value, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant, maxLines = 1)
        }
        Icon(
            Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = scheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SyncOffsetContent(
    receiver: Receiver,
    millis: Int,
    inSession: Boolean,
    playClicks: (() -> AutoCloseable?)?,
    onPreview: (Int) -> Unit,
    onSave: (Int) -> Unit,
    onCancel: () -> Unit,
) {
    var value by rememberSaveable { mutableFloatStateOf(millis.toFloat()) }
    SheetHeading(R.drawable.ic_line_sync, "Sync offset for ${receiver.displayName}")
    Text(
        "If this speaker sounds behind the others, move the offset left; if it is ahead, move it right.",
        style = MaterialTheme.typography.bodyLarge,
    )
    Spacer(Modifier.height(16.dp))
    Text(
        text = "${value.roundToInt().signed()} ms",
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.SemiBold,
    )
    Slider(
        value = value,
        onValueChange = {
            if (inSession && it.roundToInt() != value.roundToInt()) onPreview(it.roundToInt())
            value = it
        },
        valueRange = -OFFSET_RANGE_MILLIS..OFFSET_RANGE_MILLIS,
        steps = (2 * OFFSET_RANGE_MILLIS / OFFSET_STEP_MILLIS).toInt() - 1,
        modifier = Modifier.semantics { contentDescription = "Sync offset in milliseconds" },
    )
    if (playClicks != null) {
        var clicking by remember { mutableStateOf(false) }
        if (clicking) {
            LifecycleResumeEffect(Unit) {
                val playback = playClicks()
                onPauseOrDispose {
                    playback?.close()
                    clicking = false
                }
            }
        }
        TextButton(onClick = { clicking = !clicking }) {
            Text(if (clicking) "Stop clicks" else "Play sync clicks")
        }
        SheetNote("Clicks replace the music on all speakers. Adjust until you hear one click per beat.")
    } else if (inSession) {
        SheetNote("Heard as you move it.")
    }
    SheetButtons(
        confirm = "Save",
        onConfirm = { onSave(value.roundToInt()) },
        dismiss = "Cancel",
        onDismiss = onCancel,
    )
}

private fun Int.signed(): String = if (this > 0) "+$this" else "$this"

private const val OFFSET_RANGE_MILLIS = 1000f
private const val OFFSET_STEP_MILLIS = 10f
