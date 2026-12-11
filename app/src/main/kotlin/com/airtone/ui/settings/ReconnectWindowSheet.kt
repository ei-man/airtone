package com.airtone.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.airtone.R
import com.airtone.model.ReconnectWindow
import com.airtone.ui.AirToneSheet
import com.airtone.ui.SheetButtons
import com.airtone.ui.SheetHeading

/** Minutes and seconds typed in, for a window none of the presets cover. */
@Composable
fun ReconnectWindowSheet(
    current: ReconnectWindow,
    onConfirm: (ReconnectWindow) -> Unit,
    onDismiss: () -> Unit,
) {
    val seconds = current.seconds
    var minutesText by rememberSaveable { mutableStateOf(seconds?.let { (it / 60).toString() } ?: "") }
    var secondsText by rememberSaveable { mutableStateOf(seconds?.let { (it % 60).toString() } ?: "") }

    val minutes = minutesText.toLongOrNull() ?: 0L
    val remainder = secondsText.toLongOrNull() ?: 0L
    val total = minutes * 60 + remainder
    val valid = remainder < 60 && total > 0

    AirToneSheet(onDismiss = onDismiss) { close ->
        SheetHeading(R.drawable.ic_line_timer, "Keep trying for")
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            DurationField(
                value = minutesText,
                onValueChange = { minutesText = it.digits(3) },
                label = "Minutes",
                imeAction = ImeAction.Next,
                modifier = Modifier.weight(1f),
            )
            DurationField(
                value = secondsText,
                onValueChange = { secondsText = it.digits(2) },
                label = "Seconds",
                imeAction = ImeAction.Done,
                modifier = Modifier.weight(1f),
                isError = remainder >= 60,
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = if (valid) ReconnectWindow(total).label else "At least a second.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        SheetButtons(
            confirm = "Save",
            onConfirm = { close { onConfirm(ReconnectWindow(total)) } },
            confirmEnabled = valid,
            dismiss = "Cancel",
            onDismiss = { close(onDismiss) },
        )
    }
}

@Composable
private fun DurationField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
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
        modifier = modifier.fillMaxWidth(),
    )
}

private fun String.digits(max: Int): String = filter(Char::isDigit).take(max)
