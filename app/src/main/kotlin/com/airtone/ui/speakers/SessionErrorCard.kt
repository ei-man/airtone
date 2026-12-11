package com.airtone.ui.speakers

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.airtone.R
import com.airtone.model.Fix
import com.airtone.model.SessionState
import com.airtone.ui.theme.LocalLook

/**
 * Why the last start failed, until dismissed or the next start, with the phone
 * setting that fixes it and a retry. Shared by the main screen and the panel.
 */
@Composable
fun SessionErrorCard(controls: SpeakerControls, modifier: Modifier = Modifier) {
    val failed = controls.session as? SessionState.Failed ?: return
    val failure = failed.failure
    val context = LocalContext.current
    val look = LocalLook.current
    val scheme = MaterialTheme.colorScheme
    val red = scheme.error
    Row(
        modifier = modifier
            .fillMaxWidth()
            .testTag("session_error")
            .clip(look.cardShape)
            .background(look.card)
            .drawBehind { drawRect(red, size = Size(4.dp.toPx(), size.height)) }
            .padding(start = 16.dp, top = 14.dp, bottom = 14.dp, end = 4.dp),
    ) {
        Box(
            Modifier.size(36.dp).background(red.copy(alpha = 0.14f), RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_line_warn), contentDescription = null, tint = red, modifier = Modifier.size(20.dp))
        }
        Column(Modifier.weight(1f).padding(start = 12.dp, top = 2.dp)) {
            Text("Not streaming", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(2.dp))
            Text(failure.message, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            val detail = failure.technicalDetail?.takeIf { controls.showTechnicalDetails && it.isNotBlank() }
            if (detail != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = scheme.onSurfaceVariant,
                )
            }
            val receiver = failed.receiver
            val fix = failure.fix
            if (fix != null || receiver != null) {
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (fix != null) {
                        FilledTonalButton(
                            onClick = {
                                runCatching { context.startActivity(fix.intent(context)) }
                                    .onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) } }
                            },
                            modifier = Modifier.testTag("error_fix"),
                        ) { Text(fix.label) }
                    }
                    if (receiver != null) {
                        val retry = {
                            val target = controls.latestReceiver(receiver)
                            if (failure.needsPassword) controls.onEnterPassword(target) else controls.onPlay(target)
                        }
                        TextButton(onClick = retry, modifier = Modifier.testTag("error_retry")) {
                            Text(if (failure.needsPassword) "Enter password" else "Try again")
                        }
                    }
                }
            }
        }
        IconButton(onClick = controls.onDismissError, modifier = Modifier.size(40.dp)) {
            Icon(Icons.Outlined.Close, contentDescription = "Dismiss", tint = scheme.onSurfaceVariant)
        }
    }
}

private val Fix.label: String
    get() = when (this) {
        Fix.VPN -> "VPN settings"
        Fix.WIFI -> "Wi-Fi settings"
        Fix.LOCAL_NETWORK, Fix.MICROPHONE -> "App permissions"
    }

private fun Fix.intent(context: Context): Intent = when (this) {
    Fix.VPN -> Intent(Settings.ACTION_VPN_SETTINGS)
    Fix.WIFI -> Intent(Settings.Panel.ACTION_WIFI)
    Fix.LOCAL_NETWORK, Fix.MICROPHONE -> Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    )
}
