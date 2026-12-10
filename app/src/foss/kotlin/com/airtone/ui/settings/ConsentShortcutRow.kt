package com.airtone.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.R
import com.airtone.capture.ConsentShortcut
import com.airtone.capture.ConsentShortcutState
import com.airtone.shizuku.ShizukuGrant
import com.airtone.ui.RefreshOnResume
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

@Composable
fun ConsentShortcutRow() {
    val context = LocalContext.current

    RefreshOnResume { ConsentShortcutState.refresh(context) }
    val active by ConsentShortcutState.allowed.collectAsStateWithLifecycle()

    var explaining by remember { mutableStateOf(false) }

    if (explaining) {
        ConsentShortcutDialog(active = active, onDismiss = { explaining = false })
    }

    ActionRow(
        icon = R.drawable.ic_line_shortcut,
        title = "Skip Android's permission prompt",
        description = if (active) {
            "Set up. Android no longer asks each time you start."
        } else {
            "Android asks each time you start. Set this up once to stop it."
        },
        tag = "setting_consent_shortcut",
        onClick = { explaining = true },
    )
}

/** Matched by its button labels: a `testTag` does not reach into a Dialog's own window. */
@Composable
private fun ConsentShortcutDialog(active: Boolean, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var shizuku by remember { mutableStateOf(ShizukuGrant.state(context)) }
    RefreshOnResume { shizuku = ShizukuGrant.state(context) }

    // Shizuku answers its permission dialog through a listener, not an activity result.
    DisposableEffect(Unit) {
        val listener = Shizuku.OnRequestPermissionResultListener { _, _ ->
            shizuku = ShizukuGrant.state(context)
        }
        runCatching { Shizuku.addRequestPermissionResultListener(listener) }
        onDispose { runCatching { Shizuku.removeRequestPermissionResultListener(listener) } }
    }

    var attempt by remember { mutableStateOf(GrantAttempt.IDLE) }

    val command = if (active) {
        ConsentShortcut.undoCommand(context)
    } else {
        ConsentShortcut.command(context)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Android's permission prompt") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    if (active) {
                        "Android no longer asks before AirTone streams. To put " +
                            "the prompt back, run this from a computer with the " +
                            "phone connected and USB debugging on:"
                    } else {
                        "Since Android 14 the permission has to be given again " +
                            "for every session, and no app is allowed to " +
                            "remember it — only you can. Either use Shizuku, " +
                            "which needs no computer, or run this from one with " +
                            "the phone connected and USB debugging on:"
                    },
                )
                CommandBlock(command)
                Text(
                    if (active) {
                        "It takes effect immediately."
                    } else {
                        "It takes effect immediately, survives restarts and app " +
                            "updates, and is undone from this screen or by " +
                            "uninstalling AirTone."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!active) {
                    Text(
                        text = shizukuAdvice(shizuku, attempt),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (attempt == GrantAttempt.FAILED) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        },
        confirmButton = {
            if (active) {
                CopyButton(command)
            } else {
                TextButton(
                    enabled = attempt != GrantAttempt.WORKING,
                    onClick = {
                        attempt = GrantAttempt.IDLE
                        when (shizuku) {
                            ShizukuGrant.State.ABSENT ->
                                context.startActivity(ShizukuGrant.installIntent())

                            ShizukuGrant.State.STOPPED ->
                                ShizukuGrant.launchIntent(context)?.let(context::startActivity)

                            ShizukuGrant.State.UNPERMITTED -> ShizukuGrant.requestPermission()

                            ShizukuGrant.State.READY -> {
                                attempt = GrantAttempt.WORKING
                                scope.launch {
                                    ShizukuGrant.allowCaptureConsent(context)
                                    // The op is the answer, not what the shell process claimed.
                                    ConsentShortcutState.refresh(context)
                                    attempt = if (ConsentShortcutState.allowed.value) {
                                        GrantAttempt.IDLE
                                    } else {
                                        GrantAttempt.FAILED
                                    }
                                }
                            }
                        }
                    },
                ) { Text(shizukuAction(shizuku, attempt)) }
            }
        },
        dismissButton = {
            Column {
                if (!active) CopyButton(command)
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
    )
}

private enum class GrantAttempt { IDLE, WORKING, FAILED }

private fun shizukuAction(state: ShizukuGrant.State, attempt: GrantAttempt): String = when {
    attempt == GrantAttempt.WORKING -> "Working…"
    state == ShizukuGrant.State.ABSENT -> "Get Shizuku"
    state == ShizukuGrant.State.STOPPED -> "Open Shizuku"
    state == ShizukuGrant.State.UNPERMITTED -> "Allow Shizuku"
    else -> "Use Shizuku"
}

private fun shizukuAdvice(
    state: ShizukuGrant.State,
    attempt: GrantAttempt,
): String = when {
    attempt == GrantAttempt.FAILED ->
        "Shizuku could not set it. Check it is still running and try again."
    attempt == GrantAttempt.WORKING -> ""
    state == ShizukuGrant.State.ABSENT ->
        "Shizuku is a separate free app that does this without a computer. " +
            "It needs setting up once, over your phone's wireless debugging."

    state == ShizukuGrant.State.STOPPED ->
        "Shizuku is installed but not running. It has to be started again after " +
            "every restart of the phone — open it and follow its instructions."

    state == ShizukuGrant.State.UNPERMITTED ->
        "Shizuku is running. It will ask whether AirTone may use it."

    else -> "Shizuku is ready. AirTone will use it once and not again."
}

@Composable
private fun CopyButton(command: String) {
    val context = LocalContext.current
    TextButton(
        onClick = {
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            clipboard?.setPrimaryClip(ClipData.newPlainText("AirTone", command))
        },
    ) { Text("Copy command") }
}

@Composable
private fun CommandBlock(command: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = command,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 10.dp),
        )
    }
}
