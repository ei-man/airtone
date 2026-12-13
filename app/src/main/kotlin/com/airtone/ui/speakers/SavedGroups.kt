package com.airtone.ui.speakers

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import com.airtone.model.Receiver
import com.airtone.settings.AirToneSettings.GroupMember
import com.airtone.ui.Segments

private fun GroupMember.resolve(receivers: List<Receiver>): Receiver? =
    receivers.firstOrNull { it.id == id } ?: receivers.firstOrNull { it.dlna?.udn == id }

internal fun SpeakerControls.groupFor(playing: List<Receiver>): String? {
    val selected = playing.toSet()
    return groups.entries.firstOrNull { (_, members) ->
        members.size == playing.size && members.map { it.resolve(playing) }.toSet() == selected
    }?.key
}

@Composable
internal fun SavedGroup(name: String, members: List<GroupMember>, receivers: List<Receiver>, controls: SpeakerControls) {
    val targets = members.mapNotNull { it.resolve(receivers) }.distinctBy { it.id }
    val missing = members.filter { it.resolve(receivers) == null }
    val reason = when {
        missing.isNotEmpty() && missing.all { it.name != null } ->
            "Missing " + missing.joinToString { it.name.orEmpty() }
        targets.size != members.size -> "${targets.size} of ${members.size} found"
        targets.any { !it.isSupported || !it.canStreamAt(targets.first().preferredSampleRate) } ->
            "Speakers can’t play together"
        else -> null
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            FilledTonalButton(
                onClick = { controls.onPlayGroup(targets) },
                enabled = reason == null,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Play to $name") }
            Text(
                reason ?: targets.joinToString { it.displayName },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        GroupMenu(name, controls)
    }
}

private enum class GroupAction { RENAME, DELETE, VOLUME, UPDATE }

@Composable
internal fun GroupMenu(name: String?, controls: SpeakerControls, playing: List<Receiver> = emptyList()) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var action by rememberSaveable { mutableStateOf<GroupAction?>(null) }
    val dismiss = { action = null }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Outlined.MoreVert, contentDescription = name?.let { "Group settings for $it" } ?: "Group settings")
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            fun select(next: GroupAction) {
                expanded = false
                action = next
            }
            if (playing.isNotEmpty()) {
                DropdownMenuItem(text = { Text("Group volume") }, onClick = { select(GroupAction.VOLUME) })
                if (name == null && controls.groups.isNotEmpty() && playing.size == controls.session.streamingReceivers.size) {
                    DropdownMenuItem(text = { Text("Update saved group") }, onClick = { select(GroupAction.UPDATE) })
                }
            }
            if (name != null) {
                DropdownMenuItem(text = { Text("Rename") }, onClick = { select(GroupAction.RENAME) })
                DropdownMenuItem(text = { Text("Delete") }, onClick = { select(GroupAction.DELETE) })
            }
        }
    }
    when (action) {
        GroupAction.RENAME -> if (name != null) GroupNameDialog(controls, name, dismiss) {
            controls.onRenameGroup(name, it)
        }
        GroupAction.DELETE -> if (name != null) AlertDialog(
            onDismissRequest = dismiss,
            title = { Text("Delete group “$name”?") },
            text = { Text("Your speakers and their settings will stay.") },
            confirmButton = { TextButton(onClick = { dismiss(); controls.onDeleteGroup(name) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
        )
        GroupAction.VOLUME -> AlertDialog(
            onDismissRequest = dismiss,
            title = { Text("Group volume") },
            text = { VolumeMode(controls.scaleVolume, controls.onScaleVolumeChange) },
            confirmButton = { TextButton(onClick = dismiss) { Text("Done") } },
        )
        GroupAction.UPDATE -> UpdateGroup(playing, controls, dismiss)
        null -> Unit
    }
}

@Composable
private fun UpdateGroup(playing: List<Receiver>, controls: SpeakerControls, dismiss: () -> Unit) {
    var target by rememberSaveable { mutableStateOf(controls.groups.keys.singleOrNull()) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Update saved group") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Replace the speakers in this group with " + playing.joinToString { it.displayName } + "?")
                controls.groups.keys.forEach { group ->
                    TextButton(onClick = { target = group }) { Text(if (target == group) "✓ $group" else group) }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = target in controls.groups && playing.size == controls.session.streamingReceivers.size,
                onClick = {
                    target?.let { controls.onSaveGroup(it, playing) }
                    dismiss()
                },
            ) { Text("Update") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun VolumeMode(scale: Boolean, onSelect: (Boolean) -> Unit) {
    Segments(
        options = listOf(true, false),
        selected = scale,
        label = { if (it) "Keep balance" else "Same level" },
        tag = { if (it) "volume_keep_balance" else "volume_same_level" },
        onSelect = onSelect,
    )
}

@Composable
internal fun SaveGroup(playing: List<Receiver>, controls: SpeakerControls) {
    var editing by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { editing = true }, modifier = Modifier.fillMaxWidth()) { Text("Save group") }
    if (editing) GroupNameDialog(controls, null, { editing = false }, playing) { controls.onSaveGroup(it, playing) }
}

@Composable
private fun GroupNameDialog(
    controls: SpeakerControls,
    original: String?,
    dismiss: () -> Unit,
    playing: List<Receiver> = emptyList(),
    onSave: (String) -> Unit,
) {
    var input by rememberSaveable(original) { mutableStateOf(original.orEmpty()) }
    val name = input.trim()
    val taken = controls.groups.keys.any { it != original && it.equals(name, ignoreCase = true) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(if (original == null) "Save group" else "Rename group") },
        text = {
            Column {
                if (playing.isNotEmpty()) Text(playing.joinToString { it.displayName })
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text("Group name") },
                    singleLine = true,
                    isError = taken,
                    supportingText = { if (taken) Text("Choose a different name.") },
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotEmpty() && name != original && !taken,
                onClick = { onSave(name); dismiss() },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
    )
}
