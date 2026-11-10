package com.airtone.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalUriHandler
import com.airtone.R

@Composable
fun SupportRow() {
    val uriHandler = LocalUriHandler.current
    Divider()
    ActionRow(
        icon = R.drawable.ic_line_heart,
        title = "Support AirTone",
        description = "AirTone is free. If it's useful to you, you can support it on GitHub Sponsors.",
        tag = "setting_support",
        onClick = { uriHandler.openUri("https://github.com/sponsors/ei-man") },
    )
}
