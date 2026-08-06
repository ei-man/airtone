#!/usr/bin/env python3
"""Generates the Material 3 colour schemes in app/.../theme/Palettes.kt.

A Material 3 scheme is not a handful of colours, it is ~35 named roles per
mode, each pulled from a tonal palette at a specific lightness. Writing that
by hand for several themes invites exactly the kind of mistake nobody notices
until a container and its content are both dark -- so it is generated.

The tone of a Material colour *is* CIELAB L*, so a tonal palette is "hold hue
and chroma, sweep L*". That is what this does, in LCh(ab), with the chroma
reduced until the result fits inside sRGB. Google's own generator works in
CAM16 (HCT) rather than LAB, so hues land a degree or two apart from theirs;
nothing in the result depends on matching it exactly.

    python3 tools/gen_palette.py > app/src/main/kotlin/com/airtone/ui/theme/Palettes.kt
"""
import math

# name, seed, and the hue rotation for the tertiary palette
THEMES = [
    ("AMBER", "Amber", "#B4622A"),
    ("ROSE", "Rose", "#B03A5B"),
    ("PLUM", "Plum", "#8E4A87"),
    ("INDIGO", "Indigo", "#4557B0"),
    ("TEAL", "Teal", "#00696E"),
    ("FOREST", "Forest", "#3F6B3F"),
]

# Chroma per palette, from the Material 3 spec. Primary is deliberately
# saturated well past most seeds; secondary and the neutrals are nearly grey.
CHROMA = {"primary": 48, "secondary": 16, "tertiary": 24, "neutral": 4, "variant": 8}
TERTIARY_HUE_SHIFT = 60


# -- colour space ------------------------------------------------------------

def _srgb_to_linear(c):
    return c / 12.92 if c <= 0.04045 else ((c + 0.055) / 1.055) ** 2.4


def _linear_to_srgb(c):
    return 12.92 * c if c <= 0.0031308 else 1.055 * (c ** (1 / 2.4)) - 0.055


# D65, 2 degree observer.
WHITE = (0.95047, 1.00000, 1.08883)
M_RGB_XYZ = (
    (0.4124564, 0.3575761, 0.1804375),
    (0.2126729, 0.7151522, 0.0721750),
    (0.0193339, 0.1191920, 0.9503041),
)
M_XYZ_RGB = (
    (3.2404542, -1.5371385, -0.4985314),
    (-0.9692660, 1.8760108, 0.0415560),
    (0.0556434, -0.2040259, 1.0572252),
)


def hex_to_lch(value):
    value = value.lstrip("#")
    rgb = [int(value[i:i + 2], 16) / 255 for i in (0, 2, 4)]
    lin = [_srgb_to_linear(c) for c in rgb]
    xyz = [sum(m[i] * lin[i] for i in range(3)) for m in M_RGB_XYZ]

    def f(t):
        return t ** (1 / 3) if t > 216 / 24389 else (24389 / 27 * t + 16) / 116

    fx, fy, fz = (f(xyz[i] / WHITE[i]) for i in range(3))
    L = 116 * fy - 16
    a = 500 * (fx - fy)
    b = 200 * (fy - fz)
    return L, math.hypot(a, b), math.degrees(math.atan2(b, a)) % 360


def lch_to_rgb(L, C, h):
    """Returns floats, which may fall outside 0..1 when out of gamut."""
    a = C * math.cos(math.radians(h))
    b = C * math.sin(math.radians(h))
    fy = (L + 16) / 116
    fx, fz = fy + a / 500, fy - b / 200

    def finv(t):
        return t ** 3 if t ** 3 > 216 / 24389 else (116 * t - 16) * 27 / 24389

    xyz = [finv(v) * w for v, w in zip((fx, fy, fz), WHITE)]
    lin = [sum(m[i] * xyz[i] for i in range(3)) for m in M_XYZ_RGB]
    return [_linear_to_srgb(min(max(c, 0.0), 1.0)) if 0 <= c <= 1 else c for c in lin]


def tone(hue, chroma, t):
    """One tonal step as #RRGGBB, with chroma pulled in until it fits sRGB.

    Clipping the channels instead would shift the hue of exactly the tones
    that matter most -- the saturated 40 and 80 the accents come from.
    """
    lo, hi = 0.0, chroma
    best = lch_to_rgb(t, 0, hue)
    for _ in range(24):
        mid = (lo + hi) / 2
        rgb = lch_to_rgb(t, mid, hue)
        if all(-1e-6 <= c <= 1 + 1e-6 for c in rgb):
            best, lo = rgb, mid
        else:
            hi = mid
    return "#{:02X}{:02X}{:02X}".format(
        *(min(255, max(0, round(c * 255))) for c in best)
    )


def palette(hue, chroma):
    return lambda t: tone(hue, chroma, t)


# -- scheme ------------------------------------------------------------------

def scheme(seed_hex):
    _, _, hue = hex_to_lch(seed_hex)
    P = palette(hue, CHROMA["primary"])
    S = palette(hue, CHROMA["secondary"])
    T = palette((hue + TERTIARY_HUE_SHIFT) % 360, CHROMA["tertiary"])
    N = palette(hue, CHROMA["neutral"])
    V = palette(hue, CHROMA["variant"])

    light = {
        "primary": P(40), "onPrimary": P(100),
        "primaryContainer": P(90), "onPrimaryContainer": P(10),
        "inversePrimary": P(80),
        "secondary": S(40), "onSecondary": S(100),
        "secondaryContainer": S(90), "onSecondaryContainer": S(10),
        "tertiary": T(40), "onTertiary": T(100),
        "tertiaryContainer": T(90), "onTertiaryContainer": T(10),
        "background": N(98), "onBackground": N(10),
        "surface": N(98), "onSurface": N(10),
        "surfaceVariant": V(90), "onSurfaceVariant": V(30),
        "surfaceTint": P(40),
        "inverseSurface": N(20), "inverseOnSurface": N(95),
        "outline": V(50), "outlineVariant": V(80),
        "scrim": N(0),
        "surfaceBright": N(98), "surfaceDim": N(87),
        "surfaceContainerLowest": N(100), "surfaceContainerLow": N(96),
        "surfaceContainer": N(94), "surfaceContainerHigh": N(92),
        "surfaceContainerHighest": N(90),
    }
    dark = {
        "primary": P(80), "onPrimary": P(20),
        "primaryContainer": P(30), "onPrimaryContainer": P(90),
        "inversePrimary": P(40),
        "secondary": S(80), "onSecondary": S(20),
        "secondaryContainer": S(30), "onSecondaryContainer": S(90),
        "tertiary": T(80), "onTertiary": T(20),
        "tertiaryContainer": T(30), "onTertiaryContainer": T(90),
        "background": N(6), "onBackground": N(90),
        "surface": N(6), "onSurface": N(90),
        "surfaceVariant": V(30), "onSurfaceVariant": V(80),
        "surfaceTint": P(80),
        "inverseSurface": N(90), "inverseOnSurface": N(20),
        "outline": V(60), "outlineVariant": V(30),
        "scrim": N(0),
        "surfaceBright": N(24), "surfaceDim": N(6),
        "surfaceContainerLowest": N(4), "surfaceContainerLow": N(10),
        "surfaceContainer": N(12), "surfaceContainerHigh": N(17),
        "surfaceContainerHighest": N(22),
    }
    return light, dark, P(40), P(80)


# Error stays constant across themes, exactly as Material 3 specifies: a
# warning must not change meaning because someone picked a different accent.
ERROR_LIGHT = {
    "error": "#BA1A1A", "onError": "#FFFFFF",
    "errorContainer": "#FFDAD6", "onErrorContainer": "#410002",
}
ERROR_DARK = {
    "error": "#FFB4AB", "onError": "#690005",
    "errorContainer": "#93000A", "onErrorContainer": "#FFDAD6",
}


def emit_scheme(builder, roles, errors):
    lines = [f"    {builder}("]
    for key, value in list(roles.items()) + list(errors.items()):
        lines.append(f"        {key} = Color(0xFF{value.lstrip('#')}),")
    lines.append("    )")
    return "\n".join(lines)


def main():
    print("""// GENERATED by tools/gen_palette.py -- do not edit by hand.
//
// Regenerate with:
//   python3 tools/gen_palette.py > app/src/main/kotlin/com/airtone/ui/theme/Palettes.kt
//
// Each theme is a full Material 3 scheme. Every role is set explicitly,
// including the surfaceContainer family: any role left to the default falls
// back to M3's baseline purple, which clashes with everything around it.
package com.airtone.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

/** Light and dark schemes for one theme, plus the swatch shown in settings. */
internal class Palette(
    val light: ColorScheme,
    val dark: ColorScheme,
    val lightSwatch: Color,
    val darkSwatch: Color,
)
""")

    for const, _label, seed in THEMES:
        light, dark, swatch_l, swatch_d = scheme(seed)
        print(f"/** Seeded from {seed}. */")
        print(f"internal val {const}_PALETTE = Palette(")
        print("    light =")
        print(emit_scheme("lightColorScheme", light, ERROR_LIGHT) + ",")
        print("    dark =")
        print(emit_scheme("darkColorScheme", dark, ERROR_DARK) + ",")
        print(f"    lightSwatch = Color(0xFF{swatch_l.lstrip('#')}),")
        print(f"    darkSwatch = Color(0xFF{swatch_d.lstrip('#')}),")
        print(")")
        print()


if __name__ == "__main__":
    main()
