package com.airtone.ui.speakers

import androidx.compose.foundation.background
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
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.airtone.R
import com.airtone.model.SessionState
import com.airtone.ui.theme.LocalLook

/** Why the last start failed, until dismissed or the next start. Shared by the main screen and the panel. */
@Composable
fun SessionErrorCard(session: SessionState, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val failure = session as? SessionState.Failed ?: return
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
        }
        IconButton(onClick = onDismiss, modifier = Modifier.size(40.dp)) {
            Icon(Icons.Outlined.Close, contentDescription = "Dismiss", tint = scheme.onSurfaceVariant)
        }
    }
}
