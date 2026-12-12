#!/usr/bin/env python3
"""Stitches the UI renders into one labelled contact sheet.

`./gradlew :app:recordRoborazziFossDebug` writes one PNG per screen state into
`app/build/renders`. Looking at them one at a time is the slow part of working on
the UI — not the render, which takes eight seconds, but the back-and-forth of
sending, opening and comparing six separate images, and the fact that a change
which fixes the idle screen and breaks the busy one is invisible until somebody
opens both.

Side by side, at a size where the whole screen fits, that comparison is free.
Everything below the last row of a screen is empty background, so each render is
cropped to its content first: an idle list with four speakers is a third of the
height of the trouble state, and padding them all to the tallest one wastes most
of the sheet.

    tools/screenshots/contact_sheet.py                       # all of them, into sheet.png
    tools/screenshots/contact_sheet.py 01-idle 03-group      # just these two
    tools/screenshots/contact_sheet.py --out /tmp/before.png # keep one to compare against

Two of these — one before a change and one after — is the fastest way to judge
a design change that there is here.
"""

from __future__ import annotations

import argparse
import pathlib
import sys

from PIL import Image, ImageDraw, ImageFont

RENDERS = pathlib.Path(__file__).resolve().parents[2] / "app/build/renders"

# Room for the caption above each screen.
LABEL_HEIGHT = 44
GAP = 24
MARGIN = 24

# The renders are a phone at 3.5x, which is far more than a side-by-side needs.
SCALE = 0.42

BACKGROUND = (24, 24, 27)
LABEL = (228, 228, 231)


def content_height(image: Image.Image) -> int:
    """Where the screen stops having anything on it.

    The background is a flat colour, so the last row that differs from the
    top-left pixel is the bottom of the content. Falls back to the full height
    for a screen that fills itself, which the busy states do.
    """
    background = image.getpixel((0, 0))
    flat = Image.new(image.mode, (image.width, 1), background)
    for y in range(image.height - 1, 0, -1):
        if image.crop((0, y, image.width, y + 1)).tobytes() != flat.tobytes():
            return min(image.height, y + 24)
    return image.height


def font(size: int) -> ImageFont.ImageFont:
    for name in ("DejaVuSans.ttf", "LiberationSans-Regular.ttf", "Arial.ttf"):
        try:
            return ImageFont.truetype(name, size)
        except OSError:
            continue
    return ImageFont.load_default()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("names", nargs="*", help="render names, without .png")
    parser.add_argument("--out", default=str(RENDERS / "sheet.png"))
    parser.add_argument("--scale", type=float, default=SCALE)
    args = parser.parse_args()

    paths = (
        [RENDERS / f"{name}.png" for name in args.names]
        if args.names
        else sorted(p for p in RENDERS.glob("*.png") if p.name != "sheet.png")
    )
    missing = [p for p in paths if not p.exists()]
    if missing:
        print(f"no such render: {', '.join(p.stem for p in missing)}", file=sys.stderr)
        print("run ./gradlew :app:recordRoborazziFossDebug first", file=sys.stderr)
        return 1

    tiles = []
    for path in paths:
        image = Image.open(path).convert("RGB")
        image = image.crop((0, 0, image.width, content_height(image)))
        size = (round(image.width * args.scale), round(image.height * args.scale))
        tiles.append((path.stem, image.resize(size, Image.LANCZOS)))

    width = MARGIN * 2 + sum(t.width for _, t in tiles) + GAP * (len(tiles) - 1)
    height = MARGIN * 2 + LABEL_HEIGHT + max(t.height for _, t in tiles)

    sheet = Image.new("RGB", (width, height), BACKGROUND)
    draw = ImageDraw.Draw(sheet)
    caption = font(22)

    x = MARGIN
    for name, tile in tiles:
        draw.text((x, MARGIN), name, fill=LABEL, font=caption)
        sheet.paste(tile, (x, MARGIN + LABEL_HEIGHT))
        x += tile.width + GAP

    sheet.save(args.out)
    print(args.out)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
