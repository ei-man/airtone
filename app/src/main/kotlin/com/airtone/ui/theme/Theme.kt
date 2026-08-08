package com.airtone.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId

/**
 * The colours the user can pick from, in settings.
 *
 * A fixed set rather than a free colour wheel. Generating a correct Material 3
 * scheme from an arbitrary seed needs Google's CAM16 machinery, and a scheme
 * from a seed nobody has looked at is unverified by definition — some land
 * flat or muddy. Six hues spread around the wheel cover what anyone actually
 * wants, and every one of them has been looked at in both light and dark.
 *
 * [MATCH_WALLPAPER] is the Material You behaviour and is *not* the default.
 * It was the default until this was added, and it is what made the app look
 * like a developer tool: the scheme came from whatever wallpaper happened to
 * be set, so AirTone had no identity of its own. Kept as an option because
 * some people do want everything on their phone to match.
 *
 * Palettes live in the generated `Palettes.kt`; see `tools/gen_palette.py`.
 */
enum class ThemeColor(val label: String) {
    AMBER("Amber"),
    ROSE("Rose"),
    PLUM("Plum"),
    INDIGO("Indigo"),
    TEAL("Teal"),
    FOREST("Forest"),
    MATCH_WALLPAPER("Match my wallpaper"),
    ;

    internal val palette: Palette?
        get() = when (this) {
            AMBER -> AMBER_PALETTE
            ROSE -> ROSE_PALETTE
            PLUM -> PLUM_PALETTE
            INDIGO -> INDIGO_PALETTE
            TEAL -> TEAL_PALETTE
            FOREST -> FOREST_PALETTE
            MATCH_WALLPAPER -> null
        }

    companion object {
        val DEFAULT = AMBER

        fun fromName(name: String?): ThemeColor =
            entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

/**
 * The swatch shown in the settings picker.
 *
 * Reads the *live* scheme for the wallpaper option, so that swatch shows the
 * colour the user would actually get rather than a stand-in.
 */
@Composable
fun ThemeColor.swatch(darkTheme: Boolean = isSystemInDarkTheme()): Color {
    val palette = palette
    if (palette != null) return if (darkTheme) palette.darkSwatch else palette.lightSwatch
    return wallpaperScheme(darkTheme).primary
}

/**
 * The theme, and the one place that publishes `testTag`s to the outside world.
 *
 * A `testTag` is invisible outside the process until [testTagsAsResourceId] is
 * set: it is what maps a tag onto the accessibility node's `resource-id`, which
 * is the only stable handle `uiautomator dump` — and so `tools/ui.py` — can
 * match on. Without it the only way to name a control from a script is the
 * words it happens to be showing, which change every time the wording does.
 *
 * Set here because both activities theme themselves through this, so one line
 * covers the whole app. It is semantics only: nothing about the layout, the
 * rendering or the released build changes, and a tag costs nothing at runtime.
 *
 * It does **not** reach inside a Compose `Dialog`. A dialog is a separate
 * window with its own semantics root, so a tag placed in one would not be
 * published by this. The dialogs here are matched by their button labels
 * instead, which are two words long and have no reason to be rewritten.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun AirToneTheme(
    themeColor: ThemeColor = ThemeColor.DEFAULT,
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val palette = themeColor.palette
    val colorScheme = when {
        palette == null -> wallpaperScheme(darkTheme)
        darkTheme -> palette.dark
        else -> palette.light
    }
    MaterialTheme(colorScheme = colorScheme) {
        Box(Modifier.semantics { testTagsAsResourceId = true }) {
            content()
        }
    }
}

/**
 * Material You, from the wallpaper.
 *
 * minSdk is 34 so the API is always present, but the version guard stays: the
 * lint contract is tied to `Build.VERSION_CODES.S` and the fallback costs
 * nothing. Amber is the fallback rather than M3's baseline purple.
 */
@Composable
private fun wallpaperScheme(darkTheme: Boolean) = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
        val context = LocalContext.current
        if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    }

    darkTheme -> AMBER_PALETTE.dark
    else -> AMBER_PALETTE.light
}
