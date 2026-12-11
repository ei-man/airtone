package com.airtone.ui.permission

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.airtone.R
import com.airtone.ui.AirToneSheet
import com.airtone.ui.SheetButtons
import com.airtone.ui.SheetHeading
import com.airtone.ui.SheetNote

/** Asks for a receiver's password; [wasRejected] when a stored one failed. */
@Composable
fun PasswordPromptSheet(
    receiverName: String,
    wasRejected: Boolean,
    onSubmit: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var password by rememberSaveable { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }

    AirToneSheet(onDismiss = onDismiss) { close ->
        val submit = { if (password.isNotEmpty()) close { onSubmit(password) } }
        SheetHeading(R.drawable.ic_line_lock, if (wasRejected) "Password not accepted" else "Password needed")
        Text(
            text = if (wasRejected) {
                "$receiverName did not accept that password. Try again."
            } else {
                "$receiverName is password protected."
            },
            style = MaterialTheme.typography.bodyLarge,
            color = if (wasRejected) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("Password") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }),
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
        )
        Spacer(Modifier.height(16.dp))
        SheetNote("Stored on this phone only, encrypted, and never included in a backup.")
        SheetButtons(
            confirm = "Connect",
            onConfirm = submit,
            confirmEnabled = password.isNotEmpty(),
            dismiss = "Cancel",
            onDismiss = { close(onDismiss) },
        )
    }
}
