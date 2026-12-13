package com.airtone.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.AirToneApplication
import com.airtone.access.LocalAccess
import com.airtone.settings.AirToneSettings

/** The themes offered in settings, each in a light and a dark version ([Looks]). */
enum class AppTheme(val label: String) {
    FOREST_GLOW("Forest glow"),
    EMBER("Ember"),
    PAPER_HIFI("Paper hi-fi"),
    AURORA_GLASS("Aurora glass"),
    SWISS_BLUE("Swiss blue"),
    NEON("Neon"),
    PHONE(if (Build.VERSION.SDK_INT >= 31) "Phone's colours" else "Material"),
    CARBON("Carbon"),
    STUDIO("Studio"),
    NORDIC("Nordic"),
    SAKURA("Sakura"),
    EVENT_HORIZON("Event horizon"),
    ;

    companion object {
        val DEFAULT = FOREST_GLOW

        fun fromName(name: String?): AppTheme = entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

enum class Appearance(val label: String) {
    FOLLOW_PHONE("Follow phone"),
    LIGHT("Light"),
    DARK("Dark"),
    ;

    @Composable
    fun isDark(): Boolean = when (this) {
        FOLLOW_PHONE -> isSystemInDarkTheme()
        LIGHT -> false
        DARK -> true
    }

    companion object {
        val DEFAULT = FOLLOW_PHONE

        fun fromName(name: String?): Appearance = entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

/** What the speaker list, its controls and the screens behind them draw with. */
val LocalLook = staticCompositionLocalOf<Look> { error("No AirToneTheme") }

/** The theme as chosen in settings. */
@Composable
fun AirToneTheme(settings: AirToneSettings, content: @Composable () -> Unit) {
    val theme by settings.theme.collectAsStateWithLifecycle(initialValue = settings.currentTheme())
    val appearance by settings.appearance.collectAsStateWithLifecycle(initialValue = settings.currentAppearance())
    val store = (LocalContext.current.applicationContext as AirToneApplication).container.accessStore
    val access by store.access.collectAsStateWithLifecycle()
    CompositionLocalProvider(LocalAccess provides access) {
        AirToneTheme(access.theme(theme), appearance.isDark(), content)
    }
}

/**
 * The theme, which also publishes `testTag`s as `resource-id`s
 * ([testTagsAsResourceId]) for `tools/ui.py`. Not inside a `Dialog`, which has
 * its own semantics root: dialogs are matched by button label.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun AirToneTheme(
    theme: AppTheme = AppTheme.DEFAULT,
    dark: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val look = theme.look(dark)
    MaterialTheme(colorScheme = look.scheme) {
        CompositionLocalProvider(LocalLook provides look) {
            Box(Modifier.semantics { testTagsAsResourceId = true }) {
                content()
            }
        }
    }
}

/** The look's backdrop behind a whole screen; some themes' screens let it show through. */
@Composable
fun Backdrop(content: @Composable () -> Unit) {
    val backdrop = LocalLook.current.backdrop
    Box(Modifier.fillMaxSize().drawBehind { backdrop.forEach { drawRect(it) } }) {
        content()
    }
}

/** Switches in the look's colours: stock for Material You, borderless otherwise. */
@Composable
fun lookSwitchColors(): SwitchColors {
    if (LocalLook.current.material) return SwitchDefaults.colors()
    val scheme = MaterialTheme.colorScheme
    return SwitchDefaults.colors(
        checkedTrackColor = scheme.primary,
        checkedThumbColor = scheme.onPrimary,
        checkedBorderColor = Color.Transparent,
        uncheckedTrackColor = scheme.surfaceVariant,
        uncheckedThumbColor = scheme.onSurfaceVariant,
        uncheckedBorderColor = Color.Transparent,
    )
}

@Composable
fun AppTheme.look(dark: Boolean): Look {
    if (this != AppTheme.PHONE) return remember(this, dark) { Looks.of(this, dark) }
    if (Build.VERSION.SDK_INT < 31) return remember(dark) {
        Looks.phone(if (dark) darkColorScheme() else lightColorScheme(), dark)
    }
    val context = LocalContext.current
    return remember(context, dark) {
        Looks.phone(if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context), dark)
    }
}
