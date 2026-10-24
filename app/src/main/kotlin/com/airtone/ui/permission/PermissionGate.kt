package com.airtone.ui.permission

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
 * First-launch permissions, each explained before Android asks. Local network
 * access blocks the app until granted; the microphone is asked once and may be
 * refused, since starting a stream asks again.
 */
@Composable
fun PermissionGate(content: @Composable () -> Unit) {
    LocalNetworkStep { MicrophoneStep(content) }
}

@Composable
private fun LocalNetworkStep(content: @Composable () -> Unit) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(LocalNetworkPermission.isGranted(context)) }
    var requested by remember { mutableStateOf(false) }

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { result ->
        granted = result
        requested = true
    }

    RefreshOnResume { granted = LocalNetworkPermission.isGranted(context) }

    if (granted) {
        content()
        return
    }

    PermissionScreen(
        title = "Local network access needed",
        text = "AirTone finds AirPlay receivers on your Wi-Fi network and streams " +
            "audio to them directly. Android blocks local network connections " +
            "until you allow it.",
        allowTag = "grant_local_network",
        onAllow = { launcher.launch(LocalNetworkPermission.NAME) },
    ) {
        // Once the system stops showing the dialog, the only route left is
        // the app's settings page.
        if (requested) {
            TextButton(
                onClick = {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null),
                        ),
                    )
                },
            ) {
                Text("Open app settings")
            }
        }
    }
}

@Composable
private fun MicrophoneStep(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val settings = (context.applicationContext as AirToneApplication).container.settings
    val scope = rememberCoroutineScope()
    val asked by settings.microphoneAsked.collectAsStateWithLifecycle(initialValue = null)
    val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { scope.launch { settings.setMicrophoneAsked() } }

    when {
        granted || asked == true -> content()
        asked == false -> PermissionScreen(
            title = "Microphone permission",
            text = "Android files recording other apps' sound under the microphone " +
                "permission, so it asks for that. AirTone never turns on the " +
                "microphone: it only takes the sound your apps play.",
            allowTag = "grant_microphone",
            onAllow = { launcher.launch(Manifest.permission.RECORD_AUDIO) },
        ) {
            TextButton(onClick = { scope.launch { settings.setMicrophoneAsked() } }) {
                Text("Not now")
            }
        }
    }
}

@Composable
private fun PermissionScreen(
    title: String,
    text: String,
    allowTag: String,
    onAllow: () -> Unit,
    secondary: @Composable () -> Unit,
) {
    Scaffold { insets ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(insets)
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.size(12.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.size(24.dp))
            Button(onClick = onAllow, modifier = Modifier.testTag(allowTag)) {
                Text("Allow access")
            }
            Spacer(Modifier.size(8.dp))
            secondary()
        }
    }
}
