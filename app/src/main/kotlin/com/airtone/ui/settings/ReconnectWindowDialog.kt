package com.airtone.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.airtone.model.ReconnectWindow

/** Minutes and seconds typed in, for a window none of the presets cover. */
@Composable
fun ReconnectWindowDialog(
    current: ReconnectWindow,
    onConfirm: (ReconnectWindow) -> Unit,
    onDismiss: () -> Unit,
) {
    val seconds = current.seconds
    var minutesText by remember { mutableStateOf(seconds?.let { (it / 60).toString() } ?: "") }
    var secondsText by remember { mutableStateOf(seconds?.let { (it % 60).toString() } ?: "") }

    val minutes = minutesText.toLongOrNull() ?: 0L
    val remainder = secondsText.toLongOrNull() ?: 0L
    val total = minutes * 60 + remainder
    val valid = remainder < 60 && total > 0

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Keep trying for") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    DurationField(
                        value = minutesText,
                        onValueChange = { minutesText = it.digits(3) },
                        label = "Minutes",
                        tag = "reconnect_custom_minutes",
                        imeAction = ImeAction.Next,
                        modifier = Modifier.weight(1f),
                    )
                    DurationField(
                        value = secondsText,
                        onValueChange = { secondsText = it.digits(2) },
                        label = "Seconds",
                        tag = "reconnect_custom_seconds",
                        imeAction = ImeAction.Done,
                        modifier = Modifier.weight(1f),
                        isError = remainder >= 60,
                    )
                }
                Text(
                    text = if (valid) ReconnectWindow(total).label else "At least a second.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(ReconnectWindow(total)) },
                enabled = valid,
                modifier = Modifier.testTag("reconnect_custom_save"),
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun DurationField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    tag: String,
    imeAction: ImeAction,
    modifier: Modifier,
    isError: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        isError = isError,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = imeAction),
        modifier = modifier
            .fillMaxWidth()
            .testTag(tag),
    )
}

private fun String.digits(max: Int): String = filter(Char::isDigit).take(max)
