package com.airtone.ui.capture

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.airtone.R
import com.airtone.capture.CaptureSource
import com.airtone.capture.InstalledApp
import com.airtone.capture.InstalledApps
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Everything the phone plays, or selected apps: [recent] and the music players are
 * suggested above the full list. Matched by its labels in tests: a `testTag`
 * does not reach into a Dialog's own window.
 *
 * [asksConsent]: Android's recording prompt follows the next start, and its
 * own app option doesn't decide what plays.
 */
@Composable
fun SourcePickerDialog(
    selected: CaptureSource?,
    recent: Set<String>,
    asksConsent: Boolean,
    onPick: (CaptureSource) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val apps by InstalledApps.apps.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    // Clearing the last app must never silently widen capture to all audio.
    var selection by rememberSaveable {
        mutableStateOf((selected as? CaptureSource.Apps)?.packages?.toList())
    }
    val checked = selection.orEmpty()
    val choose: (String) -> Unit = { name ->
        selection = if (name in checked) checked - name else checked + name
    }

    // Shows the last list at once and swaps in a fresh one, for apps installed since.
    LaunchedEffect(Unit) { InstalledApps.refresh(context) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .fillMaxHeight(0.8f),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(Modifier.padding(top = 24.dp)) {
                Text(
                    text = "What to stream",
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(horizontal = 24.dp),
                )
                Text(
                    text = "Apps that block recording stay silent." +
                        if (asksConsent) " Android’s screen-sharing prompt won’t change your audio selection." else "",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                )

                val loaded = apps
                if (loaded != null) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = { Text("Search apps") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 8.dp),
                    )
                }

                val (chosen, remaining) = remember(loaded, checked) {
                    loaded.orEmpty().partition { it.packageName in checked }
                }
                val suggested = remember(remaining, recent) {
                    (remaining.filter { it.packageName in recent } + remaining.filter { it.music })
                        .distinct().take(5)
                }
                val matches = remember(loaded, query, remaining, suggested) {
                    if (query.isBlank()) remaining - suggested
                    else loaded.orEmpty().filter { it.label.contains(query.trim(), ignoreCase = true) }
                }
                LazyColumn(Modifier.weight(1f)) {
                    if (query.isBlank()) {
                        item {
                            SourceRow(
                                icon = painterResource(R.drawable.ic_line_wave),
                                tinted = true,
                                title = CaptureSource.ALL_AUDIO_LABEL,
                                subtitle = "Everything your phone plays",
                                chosen = selection == null,
                                onClick = { selection = if (selection == null) emptyList() else null },
                            )
                        }
                        if (chosen.isNotEmpty()) {
                            item { Heading("Selected apps") }
                            items(chosen, key = { "selected/${it.packageName}" }) { app ->
                                AppRow(app, true, choose)
                            }
                        }
                        if (suggested.isNotEmpty()) {
                            item { Heading("Suggested apps") }
                            items(suggested, key = { "suggested/${it.packageName}" }) { app ->
                                AppRow(app, false, choose)
                            }
                        }
                        if (matches.isNotEmpty()) item {
                            Heading(if (chosen.isEmpty() && suggested.isEmpty()) "All apps" else "Other apps")
                        }
                    }
                    if (loaded == null) {
                        item {
                            Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator()
                            }
                        }
                    } else {
                        items(matches, key = { it.packageName }) { app ->
                            AppRow(app, app.packageName in checked, choose)
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    val available = chosen.mapTo(mutableSetOf()) { it.packageName }
                    TextButton(
                        enabled = selection == null || available.isNotEmpty(),
                        onClick = {
                            onPick(if (selection == null) CaptureSource.SystemAudio else CaptureSource.Apps(available))
                        },
                    ) { Text(if (selection == null) "Apply" else "Apply (${available.size})") }
                }
            }
        }
    }
}

@Composable
private fun Heading(text: String) {
    Text(
        text = text.uppercase(),
        style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 1.sp),
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 4.dp),
    )
}

@Composable
private fun AppRow(app: InstalledApp, chosen: Boolean, choose: (String) -> Unit) {
    SourceRow(
        icon = remember(app.icon) { BitmapPainter(app.icon) },
        tinted = false,
        title = app.label,
        subtitle = null,
        chosen = chosen,
        onClick = { choose(app.packageName) },
    )
}

@Composable
private fun SourceRow(
    icon: Painter,
    tinted: Boolean,
    title: String,
    subtitle: String?,
    chosen: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = chosen, role = Role.Checkbox) { onClick() }
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (tinted) {
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(scheme.secondaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = scheme.onSecondaryContainer, modifier = Modifier.size(22.dp))
            }
        } else {
            Icon(icon, contentDescription = null, tint = Color.Unspecified, modifier = Modifier.size(40.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
        }
        Checkbox(checked = chosen, onCheckedChange = null)
    }
}
