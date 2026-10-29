package com.airtone.ui.permission

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.AirToneApplication
import com.airtone.ui.RefreshOnResume
import kotlinx.coroutines.launch

/**
 * First-launch permissions on one screen, each explained and asked on its own.
 * Local network access blocks the app until granted; the microphone and
 * notifications may be skipped, since starting a stream asks again.
 */
@Composable
fun PermissionGate(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val settings = (context.applicationContext as AirToneApplication).container.settings
    val scope = rememberCoroutineScope()
    val asked by settings.permissionsAsked.collectAsStateWithLifecycle(initialValue = null)
    var grants by remember { mutableStateOf(Grants.of(context)) }
    // Android stops showing its dialog after two refusals; then only settings can.
    var refused by remember { mutableStateOf(emptySet<String>()) }

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        grants = Grants.of(context)
        refused = refused + result.filter { (permission, granted) ->
            !granted && activity?.shouldShowRequestPermissionRationale(permission) == false
        }.keys
    }

    RefreshOnResume { grants = Grants.of(context) }
    LaunchedEffect(asked, grants) {
        if (asked == false && grants.missing().isEmpty()) settings.setPermissionsAsked()
    }

    val optionalPending = asked == false && grants.missing().isNotEmpty()
    when {
        asked == null -> Unit
        grants.localNetwork && !optionalPending -> content()
        else -> PermissionScreen(
            grants = grants,
            refused = refused,
            onAllow = { permission ->
                if (permission in refused) {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null),
                        ),
                    )
                } else {
                    launcher.launch(arrayOf(permission))
                }
            },
            onContinue = { scope.launch { settings.setPermissionsAsked() } },
        )
    }
}

internal data class Grants(val localNetwork: Boolean, val microphone: Boolean, val notifications: Boolean) {
    fun missing() = buildList {
        if (!localNetwork) add(LocalNetworkPermission.NAME)
        if (!microphone) add(Manifest.permission.RECORD_AUDIO)
        if (!notifications) add(Manifest.permission.POST_NOTIFICATIONS)
    }

    companion object {
        fun of(context: Context) = Grants(
            localNetwork = LocalNetworkPermission.isGranted(context),
            microphone = context.isGranted(Manifest.permission.RECORD_AUDIO),
            notifications = context.isGranted(Manifest.permission.POST_NOTIFICATIONS),
        )

        private fun Context.isGranted(permission: String) =
            ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }
}

@Composable
internal fun PermissionScreen(
    grants: Grants,
    refused: Set<String>,
    onAllow: (String) -> Unit,
    onContinue: () -> Unit,
) {
    Scaffold { insets ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(insets)
                .verticalScroll(rememberScrollState())
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = "Before you start",
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.size(8.dp))
            Text(
                text = "AirTone needs three permissions.",
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.size(24.dp))
            Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
                PermissionRow(
                    title = "Local network",
                    need = "Needed",
                    text = "To find speakers on your Wi-Fi and stream to them directly.",
                    permission = LocalNetworkPermission.NAME,
                    tag = "allow_local_network",
                    granted = grants.localNetwork,
                    refused = refused,
                    onAllow = onAllow,
                )
                PermissionRow(
                    title = "Microphone",
                    need = "Needed to stream",
                    text = "Android considers recording other apps' sound under the microphone " +
                        "permission. AirTone never turns the microphone on: it only takes the " +
                        "audio your apps play.",
                    permission = Manifest.permission.RECORD_AUDIO,
                    tag = "allow_microphone",
                    granted = grants.microphone,
                    refused = refused,
                    onAllow = onAllow,
                )
                PermissionRow(
                    title = "Notifications",
                    need = "Optional",
                    text = "To show what's streaming, with Switch and Stop buttons.",
                    permission = Manifest.permission.POST_NOTIFICATIONS,
                    tag = "allow_notifications",
                    granted = grants.notifications,
                    refused = refused,
                    onAllow = onAllow,
                )
            }
            Spacer(Modifier.size(32.dp))
            Button(
                onClick = onContinue,
                enabled = grants.localNetwork,
                modifier = Modifier.testTag("continue_permissions"),
            ) {
                Text("Continue")
            }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    need: String,
    text: String,
    permission: String,
    tag: String,
    granted: Boolean,
    refused: Set<String>,
    onAllow: (String) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = need,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.size(4.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (granted) {
            val green = grantedGreen()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(imageVector = Icons.Default.Check, contentDescription = null, tint = green)
                Spacer(Modifier.size(4.dp))
                Text("Granted", style = MaterialTheme.typography.labelLarge, color = green)
            }
        } else {
            FilledTonalButton(onClick = { onAllow(permission) }, modifier = Modifier.testTag(tag)) {
                Text(if (permission in refused) "Settings" else "Allow")
            }
        }
    }
}

/** Fixed rather than from the theme: the seed may itself be red or orange. */
@Composable
private fun grantedGreen(): Color =
    if (MaterialTheme.colorScheme.background.luminance() < 0.5f) Color(0xFF6DD58C) else Color(0xFF1E7B34)
