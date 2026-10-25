package com.airtone.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * A full Material 3 scheme from one colour, the same way for a preset as for a
 * colour the user picked.
 *
 * Tones are CIELAB L*, which is what contrast follows: hue and chroma can be
 * anything without changing how readable text is, so only lightness is ever
 * forced. The seed itself is the primary wherever its lightness allows it.
 * Every role is set, since one left out falls back to Material's baseline
 * purple.
 */
internal object Schemes {

    fun light(seed: Color): ColorScheme {
        // A tint shows more on a light surface; any more and orange's turns pink.
        val p = Palettes(seed, neutralMax = 3.0)
        return lightColorScheme(
            primary = p.primary(min(p.seedTone, LIGHT_PRIMARY_MAX)), onPrimary = p.p(100),
            primaryContainer = p.p(90), onPrimaryContainer = p.p(10),
            inversePrimary = p.p(80),
            secondary = p.s(40), onSecondary = p.s(100),
            secondaryContainer = p.s(90), onSecondaryContainer = p.s(10),
            tertiary = p.t(40), onTertiary = p.t(100),
            tertiaryContainer = p.t(90), onTertiaryContainer = p.t(10),
            background = p.n(98), onBackground = p.n(10),
            surface = p.n(98), onSurface = p.n(10),
            surfaceVariant = p.v(90), onSurfaceVariant = p.v(30),
            surfaceTint = p.p(40),
            inverseSurface = p.n(20), inverseOnSurface = p.n(95),
            outline = p.v(50), outlineVariant = p.v(80),
            scrim = Color.Black,
            surfaceBright = p.n(98), surfaceDim = p.n(87),
            surfaceContainerLowest = p.n(100), surfaceContainerLow = p.n(96),
            surfaceContainer = p.n(94), surfaceContainerHigh = p.n(92),
            surfaceContainerHighest = p.n(90),
            // Constant, as Material specifies: a warning must not change with the accent.
            error = Color(0xFFBA1A1A), onError = Color.White,
            errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color(0xFF410002),
        )
    }

    fun dark(seed: Color): ColorScheme {
        val p = Palettes(seed, neutralMax = 6.0)
        return darkColorScheme(
            primary = p.primary(max(p.seedTone, DARK_PRIMARY_MIN)), onPrimary = p.p(20),
            primaryContainer = p.p(30), onPrimaryContainer = p.p(90),
            inversePrimary = p.p(40),
            secondary = p.s(80), onSecondary = p.s(20),
            secondaryContainer = p.s(30), onSecondaryContainer = p.s(90),
            tertiary = p.t(80), onTertiary = p.t(20),
            tertiaryContainer = p.t(30), onTertiaryContainer = p.t(90),
            background = p.n(6), onBackground = p.n(90),
            surface = p.n(6), onSurface = p.n(90),
            surfaceVariant = p.v(30), onSurfaceVariant = p.v(80),
            surfaceTint = p.p(80),
            inverseSurface = p.n(90), inverseOnSurface = p.n(20),
            outline = p.v(60), outlineVariant = p.v(30),
            scrim = Color.Black,
            surfaceBright = p.n(24), surfaceDim = p.n(6),
            surfaceContainerLowest = p.n(4), surfaceContainerLow = p.n(10),
            surfaceContainer = p.n(12), surfaceContainerHigh = p.n(17),
            surfaceContainerHighest = p.n(22),
            error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
            errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
        )
    }

    // White text on the primary needs 4.5:1, which ends at L* 50; dark text
    // (tone 20) on it gets 4.5:1 from L* 62. A few points spare on each.
    private const val LIGHT_PRIMARY_MAX = 48.0
    private const val DARK_PRIMARY_MIN = 66.0
}

/** The five tonal palettes, with chroma in proportions after Material's fidelity scheme. */
private class Palettes(seed: Color, neutralMax: Double) {
    private val lch = Lch.of(seed)
    val seedTone = lch.l

    private val secondaryChroma = max(lch.c - 32, lch.c * 0.5)
    // Capped: a vivid seed would otherwise tint every surface.
    private val neutralChroma = min(lch.c / 8, neutralMax)
    private val variantChroma = min(lch.c / 8 + 4, 10.0)

    fun primary(tone: Double) = Lch.color(tone, lch.c, lch.h)
    fun p(tone: Int) = Lch.leaningYellow(tone.toDouble(), lch.c, lch.h)
    fun s(tone: Int) = Lch.leaningYellow(tone.toDouble(), secondaryChroma, lch.h)
    fun t(tone: Int) = Lch.leaningYellow(tone.toDouble(), secondaryChroma, (lch.h + 60) % 360)
    fun n(tone: Int) = Lch.color(tone.toDouble(), neutralChroma, lch.h)
    fun v(tone: Int) = Lch.color(tone.toDouble(), variantChroma, lch.h)
}

/** CIELAB in polar form, D65. */
internal data class Lch(val l: Double, val c: Double, val h: Double) {

    companion object {
        fun of(color: Color): Lch {
            val r = linear(color.red.toDouble())
            val g = linear(color.green.toDouble())
            val b = linear(color.blue.toDouble())
            val fx = f((0.4124564 * r + 0.3575761 * g + 0.1804375 * b) / WX)
            val fy = f(0.2126729 * r + 0.7151522 * g + 0.0721750 * b)
            val fz = f((0.0193339 * r + 0.1191920 * g + 0.9503041 * b) / WZ)
            val a = 500 * (fx - fy)
            val bb = 200 * (fy - fz)
            return Lch(116 * fy - 16, hypot(a, bb), (Math.toDegrees(atan2(bb, a)) + 360) % 360)
        }

        /**
         * The colour at this lightness and hue with as much of [chroma] as sRGB
         * holds. Clipping the channels instead would shift the hue.
         */
        fun color(l: Double, chroma: Double, h: Double): Color {
            rgb(l, chroma, h)?.let { return rgbColor(it) }
            var lo = 0.0
            var hi = chroma
            var best = rgb(l, 0.0, h)!!
            repeat(24) {
                val mid = (lo + hi) / 2
                val fits = rgb(l, mid, h)
                if (fits != null) {
                    best = fits
                    lo = mid
                } else {
                    hi = mid
                }
            }
            return rgbColor(best)
        }

        /**
         * [color], but where sRGB cuts the chroma the hue may lean up to 25°
         * towards yellow, as far as more chroma pays for it: a pale orange held
         * to its hue is peach, which reads as pink. Hues over 90° from yellow
         * stay put, as purple would lean pink.
         */
        fun leaningYellow(l: Double, chroma: Double, h: Double): Color {
            val toYellow = (YELLOW - h + 540) % 360 - 180
            if (abs(toYellow) > 90) return color(l, chroma, h)
            val lean = (0..min(25.0, abs(toYellow)).toInt())
                .map { if (toYellow < 0) -it.toDouble() else it.toDouble() }
                .maxBy { reach(l, chroma, h + it) - 0.15 * abs(it) }
            return color(l, chroma, (h + lean + 360) % 360)
        }

        /** How much of [chroma] sRGB holds at this lightness and hue. */
        private fun reach(l: Double, chroma: Double, h: Double): Double {
            if (rgb(l, chroma, h) != null) return chroma
            var lo = 0.0
            var hi = chroma
            repeat(20) {
                val mid = (lo + hi) / 2
                if (rgb(l, mid, h) != null) lo = mid else hi = mid
            }
            return lo
        }

        /** Linear sRGB, or null when out of gamut. */
        private fun rgb(l: Double, c: Double, h: Double): DoubleArray? {
            val a = c * cos(Math.toRadians(h))
            val b = c * sin(Math.toRadians(h))
            val fy = (l + 16) / 116
            val x = finv(fy + a / 500) * WX
            val y = finv(fy)
            val z = finv(fy - b / 200) * WZ
            val out = doubleArrayOf(
                3.2404542 * x - 1.5371385 * y - 0.4985314 * z,
                -0.9692660 * x + 1.8760108 * y + 0.0415560 * z,
                0.0556434 * x - 0.2040259 * y + 1.0572252 * z,
            )
            return out.takeIf { rgb -> rgb.all { it in -1e-6..1 + 1e-6 } }
        }

        private fun rgbColor(linear: DoubleArray): Color {
            val (r, g, b) = linear.map { (gamma(it.coerceIn(0.0, 1.0)) * 255).roundToInt() }
            return Color(r, g, b)
        }

        private fun linear(c: Double) = if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        private fun gamma(c: Double) = if (c <= 0.0031308) 12.92 * c else 1.055 * c.pow(1 / 2.4) - 0.055
        private fun f(t: Double) = if (t > 216.0 / 24389) cbrt(t) else (24389.0 / 27 * t + 16) / 116
        private fun finv(t: Double) = if (t * t * t > 216.0 / 24389) t * t * t else (116 * t - 16) * 27 / 24389

        private const val YELLOW = 90.0
        private const val WX = 0.95047
        private const val WZ = 1.08883
    }
}
