package com.airtone.ui.settings

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import com.airtone.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PrivacyPolicyScreen(onBack: () -> Unit) {
    val resources = LocalContext.current.resources
    val policy by produceState(AnnotatedString("")) {
        value = withContext(Dispatchers.IO) {
            render(resources.openRawResource(R.raw.privacy_policy).bufferedReader().use { it.readText() })
        }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Privacy policy") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { insets ->
        Text(
            text = policy,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier
                .fillMaxSize()
                .padding(insets)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

/** Just enough Markdown for PRIVACY.md: headings, bullets, bold and bare links. */
internal fun render(markdown: String): AnnotatedString = buildAnnotatedString {
    val bold = SpanStyle(fontWeight = FontWeight.Bold)
    markdown.lines()
        .dropWhile { it.startsWith("# ") || it.isBlank() }
        .forEach { line ->
            when {
                line.startsWith("## ") -> withStyle(bold) { append(line.removePrefix("## ")) }
                line.startsWith("- ") -> {
                    append("• ")
                    appendBold(line.removePrefix("- "), bold)
                }
                else -> appendBold(line, bold)
            }
            append("\n")
        }
}

private fun AnnotatedString.Builder.appendBold(text: String, bold: SpanStyle) {
    text.split("**").forEachIndexed { index, part ->
        if (index % 2 == 1) withStyle(bold) { appendLinked(part) } else appendLinked(part)
    }
}

private fun AnnotatedString.Builder.appendLinked(text: String) {
    var from = 0
    URL.findAll(text).forEach { match ->
        append(text.substring(from, match.range.first))
        withLink(LinkAnnotation.Url(match.value)) { append(match.value) }
        from = match.range.last + 1
    }
    append(text.substring(from))
}

private val URL = Regex("""https://\S+[^\s.,;:)]""")
