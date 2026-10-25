package com.airtone.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Readability for any seed and style: the presets, and picks a free colour picker allows. */
class SchemesTest {

    private val seeds = ThemeColor.entries.mapNotNull { it.seed } + listOf(
        Color(0xFF0A1A5C), // navy
        Color(0xFFFFEB3B), // yellow
        Color(0xFF808080), // grey
        Color.White,
        Color.Black,
        Color(0xFF39FF14), // neon green
        Color(0xFFFF00FF), // magenta
    )

    @Test
    fun `text and controls stay readable for every seed and style`() {
        for (seed in seeds) {
            for (style in ThemeStyle.entries) {
                val modes = listOf(
                    "light" to schemeFor(seed, style, dark = false),
                    "dark" to schemeFor(seed, style, dark = true),
                    "black" to schemeFor(seed, style, dark = true).onBlack(),
                )
                for ((mode, scheme) in modes) {
                    val what = "%08X %s %s".format(seed.toArgb(), style, mode)
                    scheme.check(what, "onPrimary on primary", scheme.onPrimary, scheme.primary, 4.5)
                    scheme.check(what, "primary on surface", scheme.primary, scheme.surface, 3.0)
                    scheme.check(what, "onSurface on surface", scheme.onSurface, scheme.surface, 7.0)
                    scheme.check(what, "onSurface on surfaceContainer", scheme.onSurface, scheme.surfaceContainer, 7.0)
                    scheme.check(what, "onSurfaceVariant on surface", scheme.onSurfaceVariant, scheme.surface, 4.5)
                    scheme.check(
                        what, "onSecondaryContainer on secondaryContainer",
                        scheme.onSecondaryContainer, scheme.secondaryContainer, 4.5,
                    )
                }
            }
        }
    }

    @Test
    fun `a seed readable as it is stays exactly itself`() {
        val forest = ThemeColor.FOREST.seed!!
        assertEquals(forest.toArgb(), Schemes.light(forest).primary.toArgb())
        val amber = ThemeColor.AMBER.seed!!
        assertEquals(amber.toArgb(), Schemes.dark(amber).primary.toArgb())
    }

    /** The launcher icon's green (`ic_launcher_foreground` in colors.xml) is Forest's. */
    @Test
    fun `forest is the icon's colour`() {
        assertEquals(0xFF216C2A.toInt(), ThemeColor.FOREST.seed!!.toArgb())
    }

    private fun ColorScheme.check(seed: String, pair: String, a: Color, b: Color, min: Double) {
        val ratio = contrast(a, b)
        assertTrue("$seed: $pair is %.2f:1, wants %.1f".format(ratio, min), ratio >= min)
    }

    private fun contrast(a: Color, b: Color): Double {
        val (hi, lo) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }
}
