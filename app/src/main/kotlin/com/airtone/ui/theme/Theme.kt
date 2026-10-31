package com.airtone.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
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
 * [Schemes]; all but [SLATE] saturated enough to stay vivid in both modes.
 */
enum class ThemeColor(val label: String, internal val seed: Color?) {
    MATCH_WALLPAPER("Match phone's theme", null),
    // Round the colour wheel from red.
    RED("Red", Color(0xFFDC2626)),
    ORANGE("Orange", Color(0xFFEA580C)),
    AMBER("Amber", Color(0xFFF59E0B)),
    YELLOW("Yellow", Color(0xFFFACC15)),
    LIME("Lime", Color(0xFF84CC16)),
    FOREST("Forest", Color(0xFF22D464)),
    TEAL("Teal", Color(0xFF0D9488)),
    CYAN("Cyan", Color(0xFF06B6D4)),
    BLUE("Blue", Color(0xFF0284C7)),
    INDIGO("Indigo", Color(0xFF4F46E5)),
    PLUM("Plum", Color(0xFF9333EA)),
    PINK("Pink", Color(0xFFEC4899)),
    ROSE("Rose", Color(0xFFE11D48)),
    SLATE("Slate", Color(0xFF475569)),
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

/**
 * How the colour spreads over the app: AirTone's own recipe ([Schemes]), the
 * same with bolder speaker cards, or one of Google's ([GoogleSchemes]).
 */
enum class ThemeStyle(val label: String, internal val boldCards: Boolean = false) {
    AIRTONE("AirTone"),
    AIRTONE_BOLD("AirTone Bold", boldCards = true),
    TONAL_SPOT("Tonal spot"),
    NEUTRAL("Neutral"),
    VIBRANT("Vibrant"),
    EXPRESSIVE("Expressive"),
    RAINBOW("Rainbow"),
    FRUIT_SALAD("Fruit salad"),
    MONOCHROME("Monochrome"),
    FIDELITY("Fidelity"),
    CONTENT("Content"),
    ;

    companion object {
        val DEFAULT = AIRTONE

        fun fromName(name: String?): ThemeStyle =
            entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

/** AirTone Bold: the accent fills what the classic style only tints. */
internal val LocalBold = staticCompositionLocalOf { false }

/** The settings swatch: the primary the choice gives in this mode and style. */
@Composable
fun ThemeColor.swatch(customColor: Color, mode: ThemeMode, style: ThemeStyle): Color =
    colorScheme(this, customColor, mode, style).primary

/** The theme as chosen in settings. */
@Composable
fun AirToneTheme(settings: AirToneSettings, content: @Composable () -> Unit) {
    val themeColor by settings.themeColor.collectAsStateWithLifecycle(initialValue = ThemeColor.DEFAULT)
    val customColor by settings.customColor
        .collectAsStateWithLifecycle(initialValue = ThemeColor.DEFAULT_CUSTOM)
    val whenLight by settings.themeWhenLight.collectAsStateWithLifecycle(initialValue = ThemeMode.WHEN_LIGHT)
    val whenDark by settings.themeWhenDark.collectAsStateWithLifecycle(initialValue = ThemeMode.WHEN_DARK)
    val style by settings.themeStyle.collectAsStateWithLifecycle(initialValue = ThemeStyle.DEFAULT)
    AirToneTheme(themeColor, customColor, if (isSystemInDarkTheme()) whenDark else whenLight, style, content)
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
    style: ThemeStyle = ThemeStyle.DEFAULT,
    content: @Composable () -> Unit,
) {
    MaterialTheme(colorScheme = colorScheme(themeColor, customColor, mode, style)) {
        CompositionLocalProvider(LocalBold provides style.boldCards) {
            Box(Modifier.semantics { testTagsAsResourceId = true }) {
                content()
            }
        }
    }
}

/** The scheme for a seed, apart from Midnight black, which [onBlack] adds. */
internal fun schemeFor(seed: Color, style: ThemeStyle, dark: Boolean): ColorScheme = when (style) {
    ThemeStyle.AIRTONE, ThemeStyle.AIRTONE_BOLD -> if (dark) Schemes.dark(seed) else Schemes.light(seed)
    else -> GoogleSchemes.of(seed, style, dark)
}

@Composable
private fun colorScheme(
    themeColor: ThemeColor,
    customColor: Color,
    mode: ThemeMode,
    style: ThemeStyle,
): ColorScheme {
    val dark = mode.isDark
    val seed = if (themeColor == ThemeColor.CUSTOM) customColor else themeColor.seed
    val scheme = when {
        seed != null -> remember(seed, style, dark) { schemeFor(seed, style, dark) }
        // The phone's own scheme already is a style, so AirTone's leaves it be.
        style == ThemeStyle.AIRTONE || style == ThemeStyle.AIRTONE_BOLD -> wallpaperScheme(dark)
        else -> {
            val wallpaperSeed = wallpaperSeed()
            remember(wallpaperSeed, style, dark) { schemeFor(wallpaperSeed, style, dark) }
        }
    }
    return if (mode == ThemeMode.BLACK) scheme.onBlack() else scheme
}

/**
 * A dark scheme with black behind it. Each container steps down one tone
 * instead of going black too, so cards and sheets still stand off it.
 */
internal fun ColorScheme.onBlack() = copy(
    onPrimary = Color.Black,
    background = Color.Black,
    surface = Color.Black,
    surfaceDim = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = surface,
    surfaceContainer = surfaceContainerLow,
    surfaceContainerHigh = surfaceContainer,
    surfaceContainerHighest = surfaceContainerHigh,
)

/** Material You. The version guards are for lint; minSdk already covers them. */
@Composable
private fun wallpaperScheme(darkTheme: Boolean) = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
        val context = LocalContext.current
        if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    }

    darkTheme -> Schemes.dark(ThemeColor.AMBER.seed!!)
    else -> Schemes.light(ThemeColor.AMBER.seed!!)
}

/** The wallpaper's accent at mid tone, close to the seed the phone used. */
@Composable
private fun wallpaperSeed(): Color = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
    Color(LocalContext.current.getColor(android.R.color.system_accent1_500))
} else {
    ThemeColor.AMBER.seed!!
}
