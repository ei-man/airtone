package com.airtone.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test

/** Readability of every theme in both brightnesses. */
class LooksTest {

    private val failures = mutableListOf<String>()

    @Test
    fun `text and controls stay readable in every theme`() {
        for (dark in listOf(false, true)) {
            val scheme = if (dark) darkColorScheme() else lightColorScheme()
            val active = Looks.phone(scheme, dark).active
            check("Phone", "group control", active.onSurfaceVariant, active.surfaceVariant, 4.5)
        }
        for (theme in AppTheme.entries - AppTheme.PHONE) {
            for (dark in listOf(false, true)) {
                val look = Looks.of(theme, dark)
                val what = "$theme ${if (dark) "dark" else "light"}"
                val s = look.scheme
                val screen = s.background.compositeOver(s.surfaceDim)
                val card = look.card.compositeOver(screen)
                check(what, "onPrimary on primary", s.onPrimary, s.primary, 4.5)
                check(what, "primary on screen", s.primary, screen, 3.0)
                check(what, "onSurface on card", s.onSurface, card, 7.0)
                check(what, "onSurface on dialogs", s.onSurface, s.surfaceContainerHigh, 7.0)
                check(what, "onSurfaceVariant on screen", s.onSurfaceVariant, screen, 4.5)
                check(what, "onSurfaceVariant on card", s.onSurfaceVariant, card, 4.5)
                val chipBackground = if (look.chip == ChipStyle.FILLED) s.secondaryContainer.compositeOver(card) else card
                check(what, "chip text", s.onSecondaryContainer, chipBackground, 4.5)
                check(what, "unselected segment", s.onSurfaceVariant, s.surfaceVariant.compositeOver(screen), 4.5)
                look.active.checkOn(what, look)
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    /** The playing card, at the fill's middle colour where it is a gradient. */
    private fun ColorScheme.checkOn(what: String, look: Look) {
        val fill = surfaceContainer.compositeOver(look.scheme.surfaceDim)
        check(what, "playing name", onSurface, fill, 4.5)
        check(what, "playing subtitle", onSurfaceVariant, fill, 4.5)
        val chipBackground = if (look.chip == ChipStyle.FILLED) secondaryContainer.compositeOver(fill) else fill
        check(what, "playing chip", onSecondaryContainer, chipBackground, 4.5)
        check(what, "playing primary", primary, fill, 3.0)
        check(what, "playing switch", onPrimary, primary, 4.5)
        (look.activeFill as? CornerGlow)?.stops?.firstOrNull()?.second?.let { glow ->
            check(what, "playing primary on corner glow", primary, glow.compositeOver(look.scheme.surfaceDim), 3.0)
        }
    }

    private fun check(what: String, pair: String, a: Color, b: Color, min: Double) {
        val ratio = contrast(a.compositeOver(b), b)
        if (ratio < min) failures += "$what: $pair is %.2f:1, wants %.1f".format(ratio, min)
    }

    private fun contrast(a: Color, b: Color): Double {
        val (hi, lo) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }
}
