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
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.AirToneApplication
import com.airtone.R
import com.airtone.ui.RefreshOnResume
import com.airtone.ui.theme.LocalLook
import kotlinx.coroutines.launch

/** Local network access is required up front. Only microphone access is requested again at playback. */
@Composable
fun PermissionGate(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val settings = (context.applicationContext as AirToneApplication).container.settings
    val scope = rememberCoroutineScope()
    val asked by settings.permissionsAsked.collectAsStateWithLifecycle(initialValue = null)
    var grants by remember { mutableStateOf(Grants.of(context)) }
    // Android stops showing its dialog after two refusals; then only settings can.
    var refused by rememberSaveable(stateSaver = StringSetSaver) { mutableStateOf(emptySet()) }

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
        if (asked == false && grants.complete) settings.setPermissionsAsked()
    }

    val showSetup = asked == false && !grants.complete
    when {
        asked == null -> Unit
        grants.localNetwork && !showSetup -> content()
        else -> PermissionScreen(
            grants = grants,
            refused = refused,
            onAllow = { permission ->
                if (permission !in refused) {
                    launcher.launch(arrayOf(permission))
                } else if (permission == NotificationPermission.NAME) {
                    NotificationPermission.openSettings(context)
                } else {
                    runCatching {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null),
                            ),
                        )
                    }.onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) } }
                }
            },
            onContinue = { scope.launch { settings.setPermissionsAsked() } },
        )
    }
}

internal data class Grants(val localNetwork: Boolean, val microphone: Boolean, val notifications: Boolean) {
    val complete get() = localNetwork && microphone && notifications

    companion object {
        fun of(context: Context) = Grants(
            localNetwork = LocalNetworkPermission.isGranted(context),
            microphone = context.hasAudioPermission(),
            notifications = !NotificationPermission.needsPrompt || NotificationPermission.enabled(context),
        )
    }
}

internal fun Context.hasAudioPermission() =
    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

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
                .padding(horizontal = 20.dp, vertical = 24.dp),
        ) {
            Text(
                text = "Before you start",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.size(6.dp))
            Text(
                text = "Choose what AirTone can access.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.size(24.dp))
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (LocalNetworkPermission.isRequired) {
                    PermissionCard(
                        icon = R.drawable.ic_line_net,
                        title = "Local network",
                        need = "Needed",
                        text = "To find speakers on your Wi-Fi and stream to them directly.",
                        permission = LocalNetworkPermission.NAME,
                        tag = "allow_local_network",
                        granted = grants.localNetwork,
                        refused = refused,
                        onAllow = onAllow,
                    )
                }
                PermissionCard(
                    icon = R.drawable.ic_line_mic,
                    title = "Microphone",
                    need = "Needed to stream",
                    text = "Android considers app audio part of the microphone permission. AirTone never uses your microphone.",
                    permission = Manifest.permission.RECORD_AUDIO,
                    tag = "allow_microphone",
                    granted = grants.microphone,
                    refused = refused,
                    onAllow = onAllow,
                )
                if (NotificationPermission.needsPrompt) {
                    PermissionCard(
                        icon = R.drawable.ic_line_bell,
                        title = "Notifications",
                        need = "Optional",
                        optional = true,
                        text = NotificationPermission.DESCRIPTION,
                        permission = NotificationPermission.NAME,
                        tag = "allow_notifications",
                        granted = grants.notifications,
                        refused = refused,
                        onAllow = onAllow,
                    ) {
                        Image(
                            painterResource(R.drawable.streaming_notification),
                            contentDescription = "Example notification while streaming to Kitchen and Living Room",
                            contentScale = ContentScale.FillWidth,
                            modifier = Modifier
                                .align(Alignment.CenterHorizontally)
                                .padding(top = 12.dp)
                                .widthIn(max = 400.dp)
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(21)),
                        )
                    }
                }
            }
            Spacer(Modifier.size(24.dp))
            Button(
                onClick = onContinue,
                enabled = grants.localNetwork,
                modifier = Modifier.fillMaxWidth().height(52.dp).testTag("continue_permissions"),
            ) {
                Text("Continue", style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

@Composable
private fun PermissionCard(
    @DrawableRes icon: Int,
    title: String,
    need: String,
    text: String,
    permission: String,
    tag: String,
    granted: Boolean,
    refused: Set<String>,
    onAllow: (String) -> Unit,
    optional: Boolean = false,
    preview: @Composable ColumnScope.() -> Unit = {},
) {
    val look = LocalLook.current
    val scheme = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxWidth()
            .clip(look.cardShape)
            .background(look.card)
            .then(look.cardEdge?.let { Modifier.border(1.dp, it, look.cardShape) } ?: Modifier)
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(
                Modifier.size(40.dp).background(scheme.primary.copy(alpha = 0.12f), RoundedCornerShape(13.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(icon), contentDescription = null, tint = scheme.primary, modifier = Modifier.size(22.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(need, style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
            }
            if (granted) {
                val green = grantedGreen()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(imageVector = Icons.Default.Check, contentDescription = null, tint = green, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.size(4.dp))
                    Text("Granted", style = MaterialTheme.typography.labelLarge, color = green)
                }
            } else {
                Button(
                    onClick = { onAllow(permission) },
                    colors = if (optional) {
                        ButtonDefaults.buttonColors(containerColor = scheme.surfaceVariant, contentColor = scheme.onSurface)
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                    modifier = Modifier.testTag(tag),
                ) {
                    Text(if (permission in refused) "Settings" else "Allow")
                }
            }
        }
        Spacer(Modifier.size(10.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 52.dp),
        )
        preview()
    }
}

/** Fixed rather than from the theme: the seed may itself be red or orange. */
@Composable
private fun grantedGreen(): Color =
    if (LocalLook.current.dark) Color(0xFF6DD58C) else Color(0xFF1E7B34)

private val StringSetSaver = listSaver<Set<String>, String>(
    save = { it.toList() },
    restore = { it.toSet() },
)
