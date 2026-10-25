package com.airtone.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.settings.AirToneSettings

/**
 * The colours offered in settings. [MATCH_WALLPAPER] is the default; [CUSTOM]
 * is a colour of the user's own, kept in settings. The rest are seeds for
 * [Schemes], picked saturated enough to stay vivid in both modes.
 */
enum class ThemeColor(val label: String, internal val seed: Color?) {
    MATCH_WALLPAPER("Match phone's theme", null),
    AMBER("Amber", Color(0xFFF59E0B)),
    ORANGE("Orange", Color(0xFFEA580C)),
    ROSE("Rose", Color(0xFFE11D48)),
    PLUM("Plum", Color(0xFF9333EA)),
    INDIGO("Indigo", Color(0xFF4F46E5)),
    BLUE("Blue", Color(0xFF0284C7)),
    TEAL("Teal", Color(0xFF0D9488)),
    // The icon's.
    FOREST("Forest", Color(0xFF216C2A)),
    CUSTOM("Custom", null),
    ;

    companion object {
        val DEFAULT = MATCH_WALLPAPER
        val DEFAULT_CUSTOM = FOREST.seed!!

        fun fromName(name: String?): ThemeColor =
            entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

/** What AirTone wears; settings pick one for a light phone and one for a dark. */
enum class ThemeMode(val label: String) {
    LIGHT("Light"),
    DARK("Dark"),
    // Dark on true black, which an OLED screen leaves unlit.
    BLACK("Midnight black"),
    ;

    val isDark get() = this != LIGHT

    companion object {
        val WHEN_LIGHT = LIGHT
        val WHEN_DARK = BLACK

        fun fromName(name: String?, default: ThemeMode): ThemeMode =
            entries.firstOrNull { it.name == name } ?: default

        /** The phone's own, as a mode. */
        @Composable
        fun phone(): ThemeMode = if (isSystemInDarkTheme()) DARK else LIGHT
    }
}

/** The settings swatch: the primary the choice gives in this mode. */
@Composable
fun ThemeColor.swatch(customColor: Color, mode: ThemeMode): Color =
    colorScheme(this, customColor, mode).primary

/** The theme as chosen in settings. */
@Composable
fun AirToneTheme(settings: AirToneSettings, content: @Composable () -> Unit) {
    val themeColor by settings.themeColor.collectAsStateWithLifecycle(initialValue = ThemeColor.DEFAULT)
    val customColor by settings.customColor
        .collectAsStateWithLifecycle(initialValue = ThemeColor.DEFAULT_CUSTOM)
    val whenLight by settings.themeWhenLight.collectAsStateWithLifecycle(initialValue = ThemeMode.WHEN_LIGHT)
    val whenDark by settings.themeWhenDark.collectAsStateWithLifecycle(initialValue = ThemeMode.WHEN_DARK)
    AirToneTheme(themeColor, customColor, if (isSystemInDarkTheme()) whenDark else whenLight, content)
}

/**
 * The theme, which also publishes `testTag`s as `resource-id`s
 * ([testTagsAsResourceId]) for `tools/ui.py`. Not inside a `Dialog`, which has
 * its own semantics root: dialogs are matched by button label.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun AirToneTheme(
    themeColor: ThemeColor = ThemeColor.DEFAULT,
    customColor: Color = ThemeColor.DEFAULT_CUSTOM,
    mode: ThemeMode = ThemeMode.phone(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(colorScheme = colorScheme(themeColor, customColor, mode)) {
        Box(Modifier.semantics { testTagsAsResourceId = true }) {
            content()
        }
    }
}

@Composable
private fun colorScheme(themeColor: ThemeColor, customColor: Color, mode: ThemeMode): ColorScheme {
    val dark = mode.isDark
    val seed = if (themeColor == ThemeColor.CUSTOM) customColor else themeColor.seed
    val scheme = if (seed == null) {
        wallpaperScheme(dark)
    } else {
        remember(seed, dark) { if (dark) Schemes.dark(seed) else Schemes.light(seed) }
    }
    return if (mode == ThemeMode.BLACK) scheme.onBlack() else scheme
}

/**
 * A dark scheme with black behind it. Each container steps down one tone
 * instead of going black too, so cards and sheets still stand off it.
 */
internal fun ColorScheme.onBlack() = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceDim = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = surface,
    surfaceContainer = surfaceContainerLow,
    surfaceContainerHigh = surfaceContainer,
    surfaceContainerHighest = surfaceContainerHigh,
)

/** Material You. The version guard is for lint; minSdk already covers it. */
@Composable
private fun wallpaperScheme(darkTheme: Boolean) = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
        val context = LocalContext.current
        if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    }

    darkTheme -> Schemes.dark(ThemeColor.AMBER.seed!!)
    else -> Schemes.light(ThemeColor.AMBER.seed!!)
}
