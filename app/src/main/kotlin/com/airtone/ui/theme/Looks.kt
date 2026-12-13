package com.airtone.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RadialGradientShader
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

enum class SliderStyle { ROUND, THIN, BAR }

enum class ChipStyle { FILLED, OUTLINED, TEXT }

/**
 * A theme in one brightness: the Material scheme the stock components read,
 * and what the speaker list draws on top of it.
 */
@Immutable
class Look(
    val dark: Boolean,
    val scheme: ColorScheme,
    /** Painted behind every screen, back to front. */
    val backdrop: List<Brush>,
    val card: Color,
    val cardShape: Shape,
    val cardEdge: Color? = null,
    val cardShadow: Color? = null,
    /** The scheme inside the playing card. */
    val active: ColorScheme,
    val activeFill: Brush,
    val activeEdge: Color? = null,
    /** A halo round what is playing: its card's edge, slider and switch. */
    val glow: Color? = null,
    /** The playing slider's fill; [active]'s primary when null. */
    val sliderFill: Brush? = null,
    /** Material You's own controls, untouched; the styles below don't apply. */
    val material: Boolean = false,
    val slider: SliderStyle = SliderStyle.ROUND,
    val chip: ChipStyle = ChipStyle.FILLED,
    val titleWeight: FontWeight = FontWeight.Normal,
)

internal object Looks {

    fun of(theme: AppTheme, dark: Boolean): Look = when (theme) {
        AppTheme.PHONE -> error("PHONE is the wallpaper's: use phone()")
        AppTheme.FOREST_GLOW -> forest(dark)
        AppTheme.EMBER -> ember(dark)
        AppTheme.PAPER_HIFI -> paper(dark)
        AppTheme.AURORA_GLASS -> aurora(dark)
        AppTheme.SWISS_BLUE -> swiss(dark)
        AppTheme.NEON -> neon(dark)
        AppTheme.CARBON -> carbon(dark)
        AppTheme.STUDIO -> studio(dark)
        AppTheme.NORDIC -> nordic(dark)
        AppTheme.SAKURA -> sakura(dark)
        AppTheme.EVENT_HORIZON -> horizon(dark)
    }

    fun phone(scheme: ColorScheme, dark: Boolean) = Look(
        dark = dark,
        scheme = scheme,
        backdrop = listOf(SolidColor(scheme.background)),
        card = scheme.surfaceContainer,
        cardShape = RoundedCornerShape(12.dp),
        active = scheme.onPrimarySurface(),
        activeFill = SolidColor(scheme.primary),
        material = true,
    )

    private fun tonal(
        scheme: ColorScheme,
        dark: Boolean,
        start: Color,
        end: Color = start,
        radius: Int,
        slider: SliderStyle = SliderStyle.ROUND,
        chip: ChipStyle = ChipStyle.FILLED,
        weight: FontWeight = FontWeight.Medium,
        edge: Color = scheme.primary.copy(alpha = 0.22f),
        cardEdge: Color? = null,
        sliderFill: Brush? = null,
    ) = Look(
        dark = dark,
        scheme = scheme,
        backdrop = listOf(SolidColor(scheme.background)),
        card = scheme.surfaceContainer,
        cardShape = RoundedCornerShape(radius.dp),
        cardEdge = cardEdge,
        active = scheme.copy(
            surfaceContainer = lerp(start, end, 0.5f),
            onSecondaryContainer = scheme.primary,
            outlineVariant = scheme.primary.copy(alpha = 0.17f),
        ),
        activeFill = if (start == end) SolidColor(start) else Brush.linearGradient(listOf(start, end)),
        activeEdge = edge,
        sliderFill = sliderFill,
        slider = slider,
        chip = chip,
        titleWeight = weight,
    )

    private fun horizon(dark: Boolean): Look {
        val sky = if (dark) Color(0xFF09091F) else Color(0xFFFFF3E9)
        val violet = Color(0xFF9276FF)
        val coral = Color(0xFFFF746F)
        val gold = Color(0xFFFFDC85)
        val ink = Color(0xFF14112E)
        val scheme = scheme(
            dark, background = sky, clearBackground = true,
            panel = if (dark) Color(0xFF191832) else Color(0xFFFFFBF6),
            text = if (dark) Color(0xFFFFF4ED) else ink,
            muted = if (dark) Color(0xFFCAC3E6) else Color(0xFF554568),
            accent = if (dark) gold else Color(0xFF71369F),
            onAccent = if (dark) ink else Color.White,
            chip = if (dark) Color(0xFF342951) else Color(0xFFF0E1F7),
            onChip = if (dark) Color(0xFFFFDFAE) else Color(0xFF602C77),
            track = if (dark) Color(0xFF413661) else Color(0xFFEADCF2),
            outline = if (dark) Color(0xFF9280AF) else Color(0xFF967AB2),
        )
        val dusk = Color(0xFF31215C)
        return Look(
            dark = dark, scheme = scheme,
            backdrop = listOf(
                SolidColor(sky),
                Spot(0.9f, 0.06f, 0.85f, violet.copy(alpha = 0.21f)),
                Spot(0.08f, 0.9f, 0.95f, coral.copy(alpha = 0.16f)),
            ),
            card = scheme.surfaceContainer, cardShape = RoundedCornerShape(24.dp),
            cardEdge = violet.copy(alpha = 0.28f),
            active = onFill(true, dusk, Color.White).copy(
                primary = gold, onPrimary = ink, tertiary = gold, surfaceVariant = Color(0xFF504270),
            ),
            activeFill = Eclipse(ink, dusk),
            activeEdge = coral.copy(alpha = 0.66f),
            glow = coral.copy(alpha = 0.34f),
            sliderFill = Brush.horizontalGradient(listOf(Color(0xFFAE98FF), coral, gold)),
            chip = ChipStyle.OUTLINED, titleWeight = FontWeight.SemiBold,
        )
    }

    private fun carbon(dark: Boolean): Look {
        val scheme = scheme(
            dark,
            background = if (dark) Color(0xFF000000) else Color(0xFFECECEE),
            panel = if (dark) Color(0xFF101012) else Color(0xFFF7F7F9),
            text = if (dark) Color(0xFFF6F6F7) else Color(0xFF121214),
            muted = if (dark) Color(0xFFA9ABB0) else Color(0xFF57575F),
            accent = if (dark) Color(0xFFFFFFFF) else Color(0xFF101012),
            onAccent = if (dark) Color(0xFF101012) else Color(0xFFFFFFFF),
            chip = if (dark) Color(0xFF242428) else Color(0xFFE5E5E8),
            onChip = if (dark) Color(0xFFA9ABB0) else Color(0xFF57575F),
            track = if (dark) Color(0xFF37373B) else Color(0xFFD9D9DD),
            outline = if (dark) Color(0xFF696A70) else Color(0xFF82828A),
        )
        return tonal(
            scheme, dark,
            if (dark) Color(0xFF1C1C1F) else Color(0xFFFFFFFF),
            radius = 16, slider = SliderStyle.BAR, chip = ChipStyle.TEXT, weight = FontWeight.Bold,
        )
    }

    private fun studio(dark: Boolean): Look {
        val scheme = scheme(
            dark,
            background = if (dark) Color(0xFF130F0C) else Color(0xFFE9DECC),
            panel = if (dark) Color(0xFF241D18) else Color(0xFFF8F0E3),
            text = if (dark) Color(0xFFF9ECD7) else Color(0xFF32251B),
            muted = if (dark) Color(0xFFC9AF90) else Color(0xFF6E5139),
            accent = if (dark) Color(0xFFE9BF7C) else Color(0xFF834C16),
            onAccent = if (dark) Color(0xFF23170C) else Color(0xFFFFF8ED),
            chip = if (dark) Color(0xFF443323) else Color(0xFFE9D7BB),
            onChip = if (dark) Color(0xFFC9AF90) else Color(0xFF6E5139),
            track = if (dark) Color(0xFF514031) else Color(0xFFDFCCB1),
            outline = if (dark) Color(0xFF897052) else Color(0xFF988468),
        )
        return tonal(
            scheme, dark,
            if (dark) Color(0xFF382A1C) else Color(0xFFFFF8E8),
            if (dark) Color(0xFF201C19) else Color(0xFFF3E3C9),
            radius = 10, slider = SliderStyle.THIN, chip = ChipStyle.OUTLINED,
            edge = scheme.primary.copy(alpha = 0.66f),
            cardEdge = scheme.outline.copy(alpha = 0.4f),
            sliderFill = Brush.horizontalGradient(
                listOf(if (dark) Color(0xFFB77B39) else Color(0xFFB0752B), scheme.primary),
            ),
        )
    }

    private fun nordic(dark: Boolean): Look {
        val scheme = scheme(
            dark,
            background = if (dark) Color(0xFF0D1C25) else Color(0xFFEAF0F2),
            panel = if (dark) Color(0xFF162932) else Color(0xFFFDFEFE),
            text = if (dark) Color(0xFFE0F3F4) else Color(0xFF172F38),
            muted = if (dark) Color(0xFFB0CED5) else Color(0xFF405A63),
            accent = if (dark) Color(0xFF83DFCF) else Color(0xFF115E60),
            onAccent = if (dark) Color(0xFF092728) else Color(0xFFFFFFFF),
            chip = if (dark) Color(0xFF26464F) else Color(0xFFE0EEEF),
            onChip = if (dark) Color(0xFFB0CED5) else Color(0xFF405A63),
            track = if (dark) Color(0xFF355460) else Color(0xFFC0DAD9),
            outline = if (dark) Color(0xFF61858C) else Color(0xFF799599),
        )
        return tonal(
            scheme, dark,
            if (dark) Color(0xFF18434B) else Color(0xFFC6EAE2),
            if (dark) Color(0xFF153440) else Color(0xFFDEEEF5),
            radius = 24,
        )
    }

    private fun sakura(dark: Boolean): Look {
        val scheme = scheme(
            dark,
            background = if (dark) Color(0xFF20111F) else Color(0xFFFFF5F6),
            panel = if (dark) Color(0xFF321F2E) else Color(0xFFFFFFFF),
            text = if (dark) Color(0xFFFFF0F3) else Color(0xFF482033),
            muted = if (dark) Color(0xFFDDB8CF) else Color(0xFF70495A),
            accent = if (dark) Color(0xFFFFACBF) else Color(0xFF9A3158),
            onAccent = if (dark) Color(0xFF44162B) else Color(0xFFFFFFFF),
            chip = if (dark) Color(0xFF5B304C) else Color(0xFFF7DAE5),
            onChip = if (dark) Color(0xFFDDB8CF) else Color(0xFF70495A),
            track = if (dark) Color(0xFF654157) else Color(0xFFEAC8D5),
            outline = if (dark) Color(0xFF966E84) else Color(0xFFB58C9F),
        )
        return tonal(
            scheme, dark,
            if (dark) Color(0xFF59293F) else Color(0xFFFFD6DF),
            if (dark) Color(0xFF38203F) else Color(0xFFF7E6F7),
            radius = 30,
        )
    }

    private fun forest(dark: Boolean): Look {
        val green = Color(0xFF22D464)
        val scheme = if (dark) {
            scheme(
                dark, background = Color.Black, panel = Color(0xFF0E120F),
                text = Color(0xFFEEF5F0), muted = Color(0xFF8A968E),
                accent = green, onAccent = Color(0xFF00140A),
                chip = Color(0xFF1C231E), onChip = Color(0xFF8A968E),
                track = Color(0xFF1C231E), outline = Color(0xFF55615A),
            )
        } else {
            scheme(
                dark, background = Color(0xFFF2F6F3), panel = Color.White,
                text = Color(0xFF0B1A10), muted = Color(0xFF5A685F),
                accent = Color(0xFF12A150), onAccent = Color(0xFF00140A),
                chip = Color(0xFFE1E8E3), onChip = Color(0xFF5A685F),
                track = Color(0xFFE1E8E3), outline = Color(0xFFA7B3AB),
            )
        }
        val panel = scheme.surfaceContainer
        return Look(
            dark = dark,
            scheme = scheme,
            backdrop = listOf(SolidColor(scheme.background)),
            card = panel,
            cardShape = RoundedCornerShape(22.dp),
            active = if (dark) {
                scheme.copy(onSecondaryContainer = green)
            } else {
                scheme.copy(
                    primary = Color(0xFF096B33),
                    onPrimary = Color.White,
                    onSecondaryContainer = Color(0xFF096B33),
                )
            },
            activeFill = CornerGlow(
                0f to green.copy(alpha = if (dark) 0.28f else 0.30f),
                0.55f to lerp(panel, green, if (dark) 0.06f else 0.08f),
                1f to panel,
            ),
            glow = green.copy(alpha = if (dark) 0.42f else 0.25f),
            chip = ChipStyle.TEXT,
        )
    }

    private fun ember(dark: Boolean): Look {
        val scheme = if (dark) {
            scheme(
                dark, background = Color(0xFF120E0C), panel = Color(0xFF1D1714),
                text = Color(0xFFF6ECE4), muted = Color(0xFFA89688),
                accent = Color(0xFFFF7A3D), onAccent = Color(0xFF2A0E00),
                chip = Color(0xFF2A211C), onChip = Color(0xFFC9B6A8),
                track = Color(0xFF2E2520), outline = Color(0xFF6E6159),
            )
        } else {
            scheme(
                dark, background = Color(0xFFFBF3EC), panel = Color.White,
                text = Color(0xFF26160D), muted = Color(0xFF6B5344),
                accent = Color(0xFFC04512), onAccent = Color.White,
                chip = Color(0xFFF6E6DA), onChip = Color(0xFF6B4A36),
                track = Color(0xFFF0E2D7), outline = Color(0xFFBBA696),
            )
        }
        val pink = Color(0xFFC8354F)
        return Look(
            dark = dark,
            scheme = scheme,
            backdrop = listOf(SolidColor(scheme.background)),
            card = scheme.surfaceContainer,
            cardShape = RoundedCornerShape(22.dp),
            active = onFill(dark, fill = pink, onFill = Color.White),
            activeFill = Brush.linearGradient(listOf(Color(0xFFC94F1A), pink, Color(0xFFA82A62))),
        )
    }

    private fun paper(dark: Boolean): Look {
        val ink = Color(0xFF1E1A15)
        val cream = Color(0xFFF8F4EC)
        val light = scheme(
            dark = false, background = Color(0xFFEDE6DA), panel = cream,
            text = ink, muted = Color(0xFF5A5147),
            accent = Color(0xFFC03F0B), onAccent = Color.White,
            chip = Color(0xFFE2D9CA), onChip = ink,
            track = Color(0xFFE2D9CA), outline = ink,
        )
        val night = scheme(
            dark = true, background = Color(0xFF15120E), panel = Color(0xFF221E19),
            text = Color(0xFFDDD2C1), muted = Color(0xFFA99E90),
            accent = Color(0xFFF0652C), onAccent = ink,
            chip = Color(0xFF332D26), onChip = Color(0xFFDDD2C1),
            track = Color(0xFF332D26), outline = Color(0xFFD9CFBF),
        )
        // The playing card is the other brightness: ink on paper, paper at night.
        val scheme = if (dark) night else light
        val active = if (dark) {
            light.copy(
                surfaceContainer = Color(0xFFDDD2C1),
                surfaceVariant = Color(0xFFD9CFBF),
                onSurfaceVariant = Color(0xFF483F36),
            )
        } else {
            night.copy(surfaceVariant = Color(0xFF3A342C))
        }
        return Look(
            dark = dark,
            scheme = scheme,
            backdrop = listOf(SolidColor(scheme.background)),
            card = scheme.surfaceContainer,
            cardShape = RoundedCornerShape(18.dp),
            cardShadow = if (dark) null else Color(0x663C2814),
            active = active,
            activeFill = SolidColor(if (dark) Color(0xFFDDD2C1) else ink),
            slider = SliderStyle.THIN,
            chip = ChipStyle.OUTLINED,
            titleWeight = FontWeight.Bold,
        )
    }

    private fun aurora(dark: Boolean): Look {
        val violet = Color(0xFF6C5CE7)
        val scheme = if (dark) {
            scheme(
                dark, background = Color(0xFF0A0B1E), panel = Color(0xFF1A1A33),
                text = Color(0xFFF2F1FF), muted = Color(0xFFA3A2C8),
                accent = Color(0xFF8B7CFF), onAccent = Color(0xFF0A0B1E),
                chip = Color.White.copy(alpha = 0.08f), onChip = Color(0xFFC9C7F0),
                track = Color.White.copy(alpha = 0.10f), outline = Color(0xFF8E8DB3),
                clearBackground = true,
            )
        } else {
            scheme(
                dark, background = Color(0xFFF3F1FF), panel = Color.White,
                text = Color(0xFF17153A), muted = Color(0xFF5E5B86),
                accent = Color(0xFF5B4BD6), onAccent = Color.White,
                chip = Color(0x1A5B4BD6), onChip = Color(0xFF3E3399),
                track = Color(0x1417153A), outline = Color(0xFF9C99C2),
                clearBackground = true,
            )
        }
        val base = if (dark) Color(0xFF0A0B1E) else Color(0xFFF3F1FF)
        val strength = if (dark) 1f else 0.6f
        return Look(
            dark = dark,
            scheme = scheme,
            backdrop = listOf(
                SolidColor(base),
                Spot(0.15f, 0.2f, 0.75f, violet.copy(alpha = 0.55f * strength)),
                Spot(0.95f, 0.55f, 0.7f, Color(0xFF00C8C8).copy(alpha = 0.35f * strength)),
                Spot(0.2f, 1f, 0.75f, Color(0xFFE840A0).copy(alpha = 0.35f * strength)),
            ),
            card = Color.White.copy(alpha = if (dark) 0.06f else 0.55f),
            cardShape = RoundedCornerShape(22.dp),
            cardEdge = Color.White.copy(alpha = if (dark) 0.09f else 0.9f),
            active = onFill(dark, fill = Color(0xFF4A6AD0), onFill = Color.White),
            activeFill = Brush.linearGradient(listOf(Color(0xFF6A5AE0), Color(0xFF2C78B0))),
            activeEdge = Color.White.copy(alpha = 0.25f),
        )
    }

    private fun swiss(dark: Boolean): Look {
        val scheme = if (dark) {
            scheme(
                dark, background = Color(0xFF0B0B0B), panel = Color(0xFF181818),
                text = Color(0xFFF5F5F2), muted = Color(0xFF9A9A96),
                accent = Color(0xFF7385FF), onAccent = Color(0xFF0B0B0B),
                chip = Color(0xFF242424), onChip = Color(0xFFF5F5F2),
                track = Color(0xFF262626), outline = Color(0xFFD0D0CC),
            )
        } else {
            scheme(
                dark, background = Color(0xFFF5F5F2), panel = Color.White,
                text = Color(0xFF0D0D0D), muted = Color(0xFF5E5E5A),
                accent = Color(0xFF2944CD), onAccent = Color.White,
                chip = Color(0xFFF0F0EC), onChip = Color(0xFF0D0D0D),
                track = Color(0xFFEBEBE7), outline = Color(0xFF0D0D0D),
            )
        }
        val blue = if (dark) Color(0xFF354DCE) else Color(0xFF2944CD)
        return Look(
            dark = dark,
            scheme = scheme,
            backdrop = listOf(SolidColor(scheme.background)),
            card = scheme.surfaceContainer,
            cardShape = RoundedCornerShape(14.dp),
            active = onFill(dark, fill = blue, onFill = Color.White),
            activeFill = SolidColor(blue),
            slider = SliderStyle.BAR,
            titleWeight = FontWeight.ExtraBold,
        )
    }

    private fun neon(dark: Boolean): Look {
        val scheme = if (dark) {
            scheme(
                dark, background = Color(0xFF08080F), panel = Color(0xFF11111C),
                text = Color(0xFFF0F0FF), muted = Color(0xFF8A8AA8),
                accent = Color(0xFFFF2E88), onAccent = Color(0xFF08080F),
                chip = Color(0xFF1A1A2B), onChip = Color(0xFF9A9AC0),
                track = Color(0xFF1D1D30), outline = Color(0xFF4A4A66),
            )
        } else {
            scheme(
                dark, background = Color(0xFFF5F4FA), panel = Color.White,
                text = Color(0xFF15152B), muted = Color(0xFF63637E),
                accent = Color(0xFFE0137A), onAccent = Color.White,
                chip = Color(0xFFEEEEF6), onChip = Color(0xFF4A4A66),
                track = Color(0xFFE6E6F0), outline = Color(0xFFA8A8BE),
            )
        }
        val pink = scheme.primary
        val cyan = if (dark) Color(0xFF00E5FF) else Color(0xFF00A9BD)
        return Look(
            dark = dark,
            scheme = scheme,
            backdrop = listOf(SolidColor(scheme.background)),
            card = scheme.surfaceContainer,
            cardShape = RoundedCornerShape(22.dp),
            active = scheme.copy(
                secondaryContainer = cyan.copy(alpha = 0.12f),
                onSecondaryContainer = if (dark) cyan else Color(0xFF006F7C),
                tertiary = cyan,
            ),
            activeFill = SolidColor(scheme.surfaceContainer),
            activeEdge = pink,
            glow = pink.copy(alpha = if (dark) 0.55f else 0.35f),
            sliderFill = Brush.horizontalGradient(listOf(pink, cyan)),
        )
    }
}

/** Every role set: one left out falls back to Material's baseline purple. */
private fun scheme(
    dark: Boolean,
    background: Color,
    panel: Color,
    text: Color,
    muted: Color,
    accent: Color,
    onAccent: Color,
    // Kept opaque even when chips are text/outlined: maps to secondaryContainer, which paints FilledTonalButton.
    chip: Color,
    onChip: Color,
    track: Color,
    outline: Color,
    thumb: Color = accent,
    // The screens show the backdrop through; containers stay solid for dialogs and menus.
    clearBackground: Boolean = false,
): ColorScheme {
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val screen = if (clearBackground) Color.Transparent else background
    return base.copy(
        primary = accent, onPrimary = onAccent,
        primaryContainer = lerp(panel, accent, 0.22f), onPrimaryContainer = text,
        inversePrimary = accent,
        secondary = accent, onSecondary = onAccent,
        secondaryContainer = chip, onSecondaryContainer = onChip,
        tertiary = thumb, onTertiary = onAccent,
        tertiaryContainer = lerp(panel, thumb, 0.22f), onTertiaryContainer = text,
        background = screen, onBackground = text,
        surface = screen, onSurface = text,
        surfaceVariant = track, onSurfaceVariant = muted,
        surfaceTint = accent,
        inverseSurface = text, inverseOnSurface = panel,
        outline = outline, outlineVariant = lerp(panel, text, 0.12f),
        scrim = Color.Black,
        surfaceBright = lerp(panel, text, 0.08f), surfaceDim = background,
        surfaceContainerLowest = lerp(background, panel, 0.5f),
        surfaceContainerLow = panel, surfaceContainer = panel,
        surfaceContainerHigh = lerp(panel, text, 0.05f),
        surfaceContainerHighest = lerp(panel, text, 0.09f),
        // Clearer than Material's pastel, for a warning on a near-black card.
        error = if (dark) Color(0xFFFF6B5E) else Color(0xFFC4271B),
    )
}

/** For content on a strong colour: everything in [onFill], the fill showing through. */
private fun onFill(dark: Boolean, fill: Color, onFill: Color) = scheme(
    dark, background = fill, panel = fill,
    text = onFill, muted = onFill.copy(alpha = 0.94f),
    accent = onFill, onAccent = fill,
    chip = Color.Black.copy(alpha = 0.2f), onChip = onFill,
    track = Color.Black.copy(alpha = 0.22f), outline = onFill.copy(alpha = 0.6f),
).copy(
    // The words say what went wrong; red on the fill wouldn't read.
    error = onFill,
)

/**
 * The scheme turned inside out for content on [ColorScheme.primary], so stock
 * switches, sliders and chips stay readable there.
 */
private fun ColorScheme.onPrimarySurface(): ColorScheme {
    val on = onPrimary
    val base = primary
    return copy(
        primary = on,
        onPrimary = base,
        secondaryContainer = lerp(base, on, 0.25f),
        onSecondaryContainer = on,
        surface = base,
        surfaceContainer = base,
        surfaceContainerHighest = lerp(base, on, 0.2f),
        onSurface = on,
        surfaceVariant = lerp(base, on, 0.12f),
        onSurfaceVariant = on,
        outline = lerp(base, on, 0.6f),
        outlineVariant = lerp(base, on, 0.3f),
        error = on,
    )
}

/** Light spreading from the top-left corner, sized to whatever it fills. */
internal class CornerGlow(vararg val stops: Pair<Float, Color>) : ShaderBrush() {
    override fun createShader(size: Size): Shader = RadialGradientShader(
        center = Offset.Zero,
        radius = size.width * 1.2f,
        colors = stops.map { it.second },
        colorStops = stops.map { it.first },
    )
}

/** A soft spot of [color] at a fraction of the area, fading out at [radius] widths. */
private class Spot(val x: Float, val y: Float, val radius: Float, val color: Color) : ShaderBrush() {
    override fun createShader(size: Size): Shader = RadialGradientShader(
        center = Offset(size.width * x, size.height * y),
        radius = size.width * radius,
        colors = listOf(color, color.copy(alpha = 0f)),
    )
}

/** Rings sized to the card width so the corona stays round even in a tall group. */
private class Eclipse(val ink: Color, val dusk: Color) : ShaderBrush() {
    override fun createShader(size: Size): Shader = RadialGradientShader(
        center = Offset(size.width * 0.69f, size.height * 0.5f),
        radius = size.width * 0.68f,
        colors = listOf(
            ink, Color(0xFF201538), Color(0xFF78375D), Color(0xFFB05D69),
            Color(0xFF933456), Color(0xFF552C69), dusk, Color(0xFF63458D), dusk, ink,
        ),
        colorStops = listOf(0f, 0.265f, 0.279f, 0.286f, 0.294f, 0.35f, 0.435f, 0.439f, 0.443f, 1f),
    )
}
