package com.airtone.ui.settings

import androidx.annotation.RawRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.airtone.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One entry per project rather than per artifact: a licence asks for its text
 * and the copyright notices to ship, which one entry per project satisfies.
 * Update it when a dependency from a new project is added.
 */
class OpenSourceLibrary(
    val name: String,
    val notice: String,
    val licence: String,
    @RawRes val text: Int,
)

private val libraries = listOf(
    OpenSourceLibrary(
        "AirTone",
        "Copyright © 2026 ei-man",
        "GPL-3.0-only",
        R.raw.licence_gpl_3_0,
    ),
    OpenSourceLibrary(
        "Android Jetpack (AndroidX, Jetpack Compose)",
        "Copyright © The Android Open Source Project",
        "Apache-2.0",
        R.raw.licence_apache_2_0,
    ),
    OpenSourceLibrary(
        "Kotlin and kotlinx.coroutines",
        "Copyright © JetBrains s.r.o. and Kotlin contributors",
        "Apache-2.0",
        R.raw.licence_apache_2_0,
    ),
    OpenSourceLibrary(
        "Guava ListenableFuture, Okio, JSpecify",
        "Copyright © Google, Square, and the JSpecify authors",
        "Apache-2.0",
        R.raw.licence_apache_2_0,
    ),
    OpenSourceLibrary(
        "Protocol Buffers (through Jetpack DataStore)",
        "Copyright © 2008 Google Inc.",
        "BSD-3-Clause",
        R.raw.licence_bsd_3_protobuf,
    ),
    OpenSourceLibrary(
        "Apple Lossless Audio Codec (ALAC)",
        "Copyright © 2011 Apple Inc.",
        "Apache-2.0",
        R.raw.licence_apache_2_0,
    ),
    OpenSourceLibrary(
        "libsamplerate",
        "Copyright © 2012-2016 Erik de Castro Lopo",
        "BSD-2-Clause",
        R.raw.licence_bsd_2_libsamplerate,
    ),
) + flavourLibraries

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LicencesScreen(onBack: () -> Unit) {
    var openName by rememberSaveable { mutableStateOf<String?>(null) }
    val open = openName?.let { name -> libraries.firstOrNull { it.name == name } }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Libraries used") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { insets ->
        LazyColumn(Modifier.fillMaxSize().padding(insets)) {
            items(libraries) { library ->
                ListItem(
                    modifier = Modifier.clickable { openName = library.name },
                    headlineContent = { Text(library.name) },
                    supportingContent = { Text("${library.notice}\n${library.licence}") },
                )
                HorizontalDivider()
            }
            item {
                Text(
                    "AirPlay is a trademark of Apple Inc., registered in the U.S. and other countries and regions. AirTone is not affiliated with Apple.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
    }
    open?.let { LicenceDialog(it, onDismiss = { openName = null }) }
}

@Composable
private fun LicenceDialog(library: OpenSourceLibrary, onDismiss: () -> Unit) {
    val resources = LocalContext.current.resources
    val text by produceState("", library) {
        value = withContext(Dispatchers.IO) {
            resources.openRawResource(library.text).bufferedReader().use { it.readText() }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        title = { Text(library.licence) },
        text = {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        },
    )
}
