package com.airtone.ui.speakers

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import com.airtone.model.Receiver

@Composable
internal fun SavedGroup(name: String, ids: List<String>, receivers: List<Receiver>, controls: SpeakerControls) {
    val targets = ids.mapNotNull { id ->
        receivers.firstOrNull { it.id == id } ?: receivers.firstOrNull { it.dlna?.udn == id }
    }.distinctBy { it.id }
    val reason = when {
        targets.size != ids.size -> "${targets.size} of ${ids.size} found"
        targets.any { !it.isSupported || !it.canStreamAt(targets.first().preferredSampleRate) } ->
            "Speakers can’t play together"
        else -> null
    }
    var removing by rememberSaveable { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        FilledTonalButton(
            onClick = { controls.onPlayGroup(targets) },
            enabled = reason == null,
            modifier = Modifier.weight(1f),
        ) { Text(if (reason == null) "Play to $name" else "$name · $reason") }
        IconButton(onClick = { removing = true }) {
            Icon(Icons.Outlined.Delete, contentDescription = "Delete group $name")
        }
    }
    if (removing) {
        AlertDialog(
            onDismissRequest = { removing = false },
            title = { Text("Delete group “$name”?") },
            text = { Text("Your speakers and their settings will stay.") },
            confirmButton = { TextButton(onClick = { controls.onDeleteGroup(name) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { removing = false }) { Text("Cancel") } },
        )
    }
}

@Composable
internal fun SaveGroup(playing: List<Receiver>, controls: SpeakerControls) {
    val ids = playing.map { it.id }
    if (ids in controls.groups.values) return
    var editing by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { editing = true }, modifier = Modifier.fillMaxWidth()) { Text("Save group") }
    if (!editing) return
    var input by rememberSaveable { mutableStateOf("") }
    val name = input.trim()
    val taken = controls.groups.keys.any { it.equals(name, ignoreCase = true) }
    AlertDialog(
        onDismissRequest = { editing = false },
        title = { Text("Save group") },
        text = {
            Column {
                Text(playing.joinToString { it.displayName })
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
                enabled = name.isNotEmpty() && !taken,
                onClick = {
                    controls.onSaveGroup(name, ids)
                    editing = false
                },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = { editing = false }) { Text("Cancel") } },
    )
}
