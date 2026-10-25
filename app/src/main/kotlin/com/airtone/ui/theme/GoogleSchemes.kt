package com.airtone.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.materialkolor.dynamiccolor.DynamicColor
import com.materialkolor.dynamiccolor.DynamicScheme
import com.materialkolor.dynamiccolor.MaterialDynamicColors
import com.materialkolor.hct.Hct
import com.materialkolor.scheme.SchemeContent
import com.materialkolor.scheme.SchemeExpressive
import com.materialkolor.scheme.SchemeFidelity
import com.materialkolor.scheme.SchemeFruitSalad
import com.materialkolor.scheme.SchemeMonochrome
import com.materialkolor.scheme.SchemeNeutral
import com.materialkolor.scheme.SchemeRainbow
import com.materialkolor.scheme.SchemeTonalSpot
import com.materialkolor.scheme.SchemeVibrant

/** Google's Material Color Utilities schemes, as Android builds them from a wallpaper. */
internal object GoogleSchemes {

    private val roles = MaterialDynamicColors()

    fun of(seed: Color, style: ThemeStyle, dark: Boolean): ColorScheme {
        val hct = Hct.fromInt(seed.toArgb())
        val scheme: DynamicScheme = when (style) {
            ThemeStyle.TONAL_SPOT -> SchemeTonalSpot(hct, dark, CONTRAST)
            ThemeStyle.NEUTRAL -> SchemeNeutral(hct, dark, CONTRAST)
            ThemeStyle.VIBRANT -> SchemeVibrant(hct, dark, CONTRAST)
            ThemeStyle.EXPRESSIVE -> SchemeExpressive(hct, dark, CONTRAST)
            ThemeStyle.RAINBOW -> SchemeRainbow(hct, dark, CONTRAST)
            ThemeStyle.FRUIT_SALAD -> SchemeFruitSalad(hct, dark, CONTRAST)
            ThemeStyle.MONOCHROME -> SchemeMonochrome(hct, dark, CONTRAST)
            ThemeStyle.FIDELITY -> SchemeFidelity(hct, dark, CONTRAST)
            ThemeStyle.CONTENT -> SchemeContent(hct, dark, CONTRAST)
            ThemeStyle.AIRTONE, ThemeStyle.AIRTONE_BOLD -> error("$style is not Google's")
        }
        fun DynamicColor.on() = Color(getArgb(scheme))
        return ColorScheme(
            primary = roles.primary.on(),
            onPrimary = roles.onPrimary.on(),
            primaryContainer = roles.primaryContainer.on(),
            onPrimaryContainer = roles.onPrimaryContainer.on(),
            inversePrimary = roles.inversePrimary.on(),
            secondary = roles.secondary.on(),
            onSecondary = roles.onSecondary.on(),
            secondaryContainer = roles.secondaryContainer.on(),
            onSecondaryContainer = roles.onSecondaryContainer.on(),
            tertiary = roles.tertiary.on(),
            onTertiary = roles.onTertiary.on(),
            tertiaryContainer = roles.tertiaryContainer.on(),
            onTertiaryContainer = roles.onTertiaryContainer.on(),
            background = roles.background.on(),
            onBackground = roles.onBackground.on(),
            surface = roles.surface.on(),
            onSurface = roles.onSurface.on(),
            surfaceVariant = roles.surfaceVariant.on(),
            onSurfaceVariant = roles.onSurfaceVariant.on(),
            surfaceTint = roles.surfaceTint.on(),
            inverseSurface = roles.inverseSurface.on(),
            inverseOnSurface = roles.inverseOnSurface.on(),
            error = roles.error.on(),
            onError = roles.onError.on(),
            errorContainer = roles.errorContainer.on(),
            onErrorContainer = roles.onErrorContainer.on(),
            outline = roles.outline.on(),
            outlineVariant = roles.outlineVariant.on(),
            scrim = roles.scrim.on(),
            surfaceBright = roles.surfaceBright.on(),
            surfaceDim = roles.surfaceDim.on(),
            surfaceContainer = roles.surfaceContainer.on(),
            surfaceContainerHigh = roles.surfaceContainerHigh.on(),
            surfaceContainerHighest = roles.surfaceContainerHighest.on(),
            surfaceContainerLow = roles.surfaceContainerLow.on(),
            surfaceContainerLowest = roles.surfaceContainerLowest.on(),
            primaryFixed = roles.primaryFixed.on(),
            primaryFixedDim = roles.primaryFixedDim.on(),
            onPrimaryFixed = roles.onPrimaryFixed.on(),
            onPrimaryFixedVariant = roles.onPrimaryFixedVariant.on(),
            secondaryFixed = roles.secondaryFixed.on(),
            secondaryFixedDim = roles.secondaryFixedDim.on(),
            onSecondaryFixed = roles.onSecondaryFixed.on(),
            onSecondaryFixedVariant = roles.onSecondaryFixedVariant.on(),
            tertiaryFixed = roles.tertiaryFixed.on(),
            tertiaryFixedDim = roles.tertiaryFixedDim.on(),
            onTertiaryFixed = roles.onTertiaryFixed.on(),
            onTertiaryFixedVariant = roles.onTertiaryFixedVariant.on(),
        )
    }

    /** Standard contrast, as the phone's own theme uses. */
    private const val CONTRAST = 0.0
}
