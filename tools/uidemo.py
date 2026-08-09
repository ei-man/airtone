#!/usr/bin/env python3
"""Render a screen recording of a scripted gesture, with the finger drawn on.

For showing someone how to drive a screen that is not ours — the Quick Settings
editor, where the tile lands at the end and only the user can move it. Prose
does not carry a drag-and-drop, and neither does a still.

The input is a text file, one step per line, so a demo is edited by editing it
rather than by re-performing it:

    serial   emulator-5556
    out      docs/move-tile
    scale    0.5

    home
    wait     600
    swipe    540 12 540 1500 450     # pull the shade down
    tap      960 240                 # the edit pencil
    drag     830 1980 190 760 1500   # the tile, to the front
    key      BACK

Run it and out.mp4 / out.webp appear. Change a coordinate, run it again.

Three of the steps do not touch the device at all — they are direction, and they
exist because a screen recording of a correct gesture still does not teach it:

    highlight $TILE 1200            # ring one control and dim the rest
    camera    1.45 $TILE 700        # push in on it, eased, over 700 ms
    camera    1.0 700               # and back out to the whole screen

`highlight` holds the device still for its duration, so the viewer gets a beat
to find the thing before it moves. `camera` takes no time of its own: it starts
a move and the steps after it run during that move, which is what lets the
finger travel while the frame is closing in.

**The finger is composited afterwards, not captured.** `show_touches` does not
survive into `screenrecord` here, and would be a hairline ring if it did. Since
this script issues the gestures it already knows where they went, so it draws
its own — big enough to read at dialog size, and correct by construction.

It is drawn per frame in PIL rather than by an ffmpeg `overlay`, because a
filter can move an image along an expression but cannot change it, and the
pointer has to change to be understood: it stays on screen for the whole clip,
eases between touches, shrinks and brightens while pressing, and rings on a
tap. An overlay that blinks out between gestures leaves the viewer unable to
tell a drag from two taps, which was the first version of this.

The one thing it cannot know is how long `screenrecord` took to produce its
first frame, which is the whole of the sync error. That is the `offset`
directive, in seconds, and the only knob normally worth touching: if the finger
runs ahead of the UI, raise it.

**The clip is cut to loop, not to end.** It plays in a dialog on repeat, so
rather than fading to a colour it cross-dissolves its own tail over its own
head (`loopfade`): the last half-second is blended out over the first, and the
join has no flat frame in it at all. Fading to a colour cannot work here — the
app has a dozen palettes and the surface behind the clip is a different colour
in each, so any colour baked into the video is wrong in eleven of them.

`capture` is what fraction of the display `screenrecord` is asked for, and it
has to be large enough to survive `camera` cropping into it. Full resolution is
not available: the encoder refuses 1344x2992 outright (`unable to configure
video/avc codec`), and 0.75 is the largest of the obvious fractions it takes.

Gestures are single `input` calls (`tap`, `swipe`, `draganddrop`) rather than
strings of `motionevent`, because each `input` invocation costs 30-80 ms of adb
round trip - enough to make a hand-stepped drag visibly jerky, while the
framework's own interpolation is smooth. `drag` is `draganddrop`, which holds
before it moves; that dwell is what the tile editor waits for.

Every step is timed as it runs and the overlay uses the measured times, so adb
being slow shifts the UI and the finger together instead of separating them.

One trap worth knowing: **`screenrecord` writes a frame only when the screen
changes.** A demo that ends on a still therefore ends the moment the last thing
moved, and the pause meant for reading the result is not in the file at all —
the recording just looks truncated. `hold` clones the final frame back on.
"""

import argparse
import importlib.util
import os
import shlex
import subprocess
import sys
import time
from pathlib import Path


def _load_ui():
    """ui.py already knows how to read the accessibility tree; reuse it."""
    spec = importlib.util.spec_from_file_location("ui", Path(__file__).with_name("ui.py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


ui = _load_ui()

# Steps that produce a visible touch, and how many of their arguments are the
# coordinates the finger has to follow.
GESTURES = {"tap", "swipe", "drag", "press"}

# Steps that read the screen, direct the camera, or wait, rather than touching it.
PASSIVE = {"locate", "wait", "home", "key", "shell", "record", "highlight", "camera"}


class Step:
    def __init__(self, kind, args, comment):
        self.kind = kind
        # `name=value` arguments tune how the step is *drawn*; the bare ones are
        # what gets sent to the device, so they are kept apart.
        self.opts = dict(
            word.split("=", 1) for word in args if "=" in word and not word.startswith("$")
        )
        self.args = [word for word in args if "=" not in word or word.startswith("$")]
        self.comment = comment
        self.start = 0.0
        self.end = 0.0
        # Set for `highlight` from the mark it names, before `$NAME` expands to
        # a bare pair of coordinates and the name is gone.
        self.box = None

    def path(self):
        """Where the finger is over this step, as ((x0, y0), (x1, y1))."""
        a = [int(v) for v in self.args[:4]]
        if self.kind in ("tap", "press"):
            return (a[0], a[1]), (a[0], a[1])
        return (a[0], a[1]), (a[2], a[3])


def parse(path):
    """Split the script into a settings dict and a list of steps."""
    settings = {
        "serial": os.environ.get("ANDROID_SERIAL", ""),
        "out": "uidemo",
        "install": "",
        "fps": "24",
        "width": "0",
        "capture": "0.75",
        "frame": "",
        "offset": "0.0",
        "trim": "0",
        "tail": "0.6",
        "hold": "1.6",
        "loopfade": "0.45",
        "fadein": "0.0",
        "fadeout": "0.0",
        "fadecolor": "black",
        "finger": "46",
        "dragalpha": "0.62",
        "exit": "0.55",
        "spotcolor": "255,255,255",
        "spotdim": "0,0,0",
        "spotscrim": "0.5",
        "bitrate": "12000000",
    }
    steps = []
    for raw in Path(path).read_text().splitlines():
        line, _, comment = raw.partition("#")
        parts = shlex.split(line)
        if not parts:
            continue
        kind, args = parts[0], parts[1:]
        if kind in settings:
            settings[kind] = " ".join(args)
        else:
            steps.append(Step(kind, args, comment.strip()))
    return settings, steps


def adb(serial, *args, **kw):
    return subprocess.run(["adb", "-s", serial, *args], **kw)


def even(n):
    """h264 refuses odd dimensions, and says so only from inside libx264."""
    return int(n) // 2 * 2


def locate(serial, name, needle, marks, boxes):
    """Remember where something on screen is, so a step can aim at it by name.

    Tile order is the thing this demo is about, so hard-coded coordinates rot
    the moment the layout shifts by one slot — and a blind replay then drags a
    confidently wrong tile. `locate TILE Speakers` reads the position out of the
    accessibility tree instead, and `$TILE` expands to it.

    A dump costs about three seconds, which is three seconds of frozen screen if
    it happens mid-recording. Locate in the setup half and use the mark in the
    recorded half; the layout is the same by then.
    """
    nodes = ui.screen(serial)
    # Exact first: "Add tile" is also a prefix of "Add tile to Quick Settings",
    # and the title is the one that comes first in the tree and is not tappable.
    found = ui.find(nodes, needle, exact=True) or ui.find(nodes, needle)
    try:
        target = ui.resolve_target(nodes, found[:1], needle, None)
    except ui.UiError as error:
        sys.exit(f"locate {name}: {error}")
    marks[name] = target.centre
    # The outline too, so `highlight` can ring the control itself rather than
    # a circle guessed around its middle.
    boxes[name] = target.bounds
    print(f"  locate  ${name} = {target.centre[0]},{target.centre[1]}  ({needle})")


def expand(args, marks):
    """`$NAME` becomes the two arguments x and y."""
    out = []
    for arg in args:
        if arg.startswith("$"):
            x, y = marks[arg[1:]]
            out += [str(x), str(y)]
        else:
            out.append(arg)
    return out


def run_step(serial, step):
    """Perform one step, recording when it actually started and ended."""
    a = step.args
    if step.kind == "wait":
        cmd = None
    elif step.kind == "highlight":
        # Drawn, not sent — but it holds the device still while it plays, so
        # the viewer is reading a stopped screen rather than chasing one.
        cmd = None
    elif step.kind == "camera":
        # Takes no time: the move runs underneath whatever comes next.
        cmd = None
    elif step.kind == "home":
        cmd = ["shell", "input", "keyevent", "KEYCODE_HOME"]
    elif step.kind == "key":
        name = a[0] if a[0].startswith("KEYCODE_") else "KEYCODE_" + a[0]
        cmd = ["shell", "input", "keyevent", name]
    elif step.kind == "tap":
        cmd = ["shell", "input", "tap", a[0], a[1]]
    elif step.kind == "press":
        # A swipe that goes nowhere is how `input` spells long-press.
        cmd = ["shell", "input", "swipe", a[0], a[1], a[0], a[1], a[2]]
    elif step.kind == "swipe":
        cmd = ["shell", "input", "swipe", *a[:5]]
    elif step.kind == "drag":
        cmd = ["shell", "input", "draganddrop", *a[:5]]
    elif step.kind == "shell":
        # adb joins these into one line for the device's sh, so a tile spec like
        # custom(pkg/cls) has to survive a second round of shell quoting.
        cmd = ["shell", *(shlex.quote(word) for word in a)]
    else:
        sys.exit(f"unknown step: {step.kind}")

    step.start = time.monotonic()
    if cmd:
        adb(serial, *cmd, check=True, capture_output=True)
    if step.kind == "wait":
        time.sleep(int(a[0]) / 1000.0)
    elif step.kind == "highlight":
        time.sleep(int(a[-1]) / 1000.0)
    step.end = time.monotonic()


# How the pointer behaves. A hand does not blink out of existence between
# touches, and an overlay that does is the thing that makes a demo unreadable:
# it appears somewhere, jumps, appears somewhere else, and the viewer never
# learns whether a move was a drag or two separate taps.
CONTACT_RAMP = 0.10     # seconds to press down or lift, so contact is legible
TRAVEL_PAD = 0.09       # a beat of stillness either side of moving between touches
TAP_DWELL = 0.22        # a tap is instantaneous; hold it long enough to be seen
RIPPLE_SECONDS = 0.5


def clamp(value, low=0.0, high=1.0):
    return max(low, min(high, value))


def smoothstep(u):
    u = clamp(u)
    return u * u * (3.0 - 2.0 * u)


def gestures_of(steps, settings):
    """The touches, in device pixels and on the output timeline.

    Device pixels and not output ones because `camera` can be cropping into the
    frame by the time any of this is drawn, so every coordinate has to go
    through the same transform as the picture — see `to_output`.
    """
    offset = float(settings["offset"]) - float(settings["trim"])
    out = []
    for step in steps:
        if step.kind not in GESTURES:
            continue
        (x0, y0), (x1, y1) = step.path()
        t0 = step.start + offset
        t1 = step.end + offset
        if step.kind in ("tap", "press"):
            t1 = max(t1, t0 + TAP_DWELL)
        # The shade does not follow an injected swipe — it opens as a fling once
        # the gesture ends. Left alone the finger crosses a frozen screen and
        # then stops dead as the screen finally moves. `delay` holds it at the
        # start until the fling fires and `linger` keeps it going through the
        # animation, so the two line up. Both are drawing-only.
        #
        # A longer swipe command is still worth having, even though nothing
        # tracks it: the fling it ends in is gentler, and the shade's own
        # animation stretches from about 0.4 s to 0.7 s, which is the actual
        # "slower" everybody can see.
        t0 += float(step.opts.get("delay", 0)) / 1000.0
        t1 += float(step.opts.get("linger", 0)) / 1000.0
        t1 = max(t1, t0 + 0.05)
        out.append({
            "t0": t0,
            "t1": max(t1, t0 + 0.05),
            "p0": (float(x0), float(y0)),
            "p1": (float(x1), float(y1)),
            "kind": step.kind,
        })
    return out


def highlights_of(steps, settings):
    """The spotlights, as device-pixel boxes on the output timeline."""
    offset = float(settings["offset"]) - float(settings["trim"])
    out = []
    for step in steps:
        if step.kind != "highlight":
            continue
        if step.box is None:
            x, y = int(step.args[0]), int(step.args[1])
            half = int(step.opts.get("size", 220))
            box = (x - half, y - half // 2, x + half, y + half // 2)
        else:
            box = step.box
        out.append({"t0": step.start + offset, "t1": step.end + offset, "box": box})
    return out


def cameras_of(steps, settings, base):
    """The camera moves: where the frame is heading, and how long it takes."""
    offset = float(settings["offset"]) - float(settings["trim"])
    mid_x, mid_y = (base[0] + base[2]) / 2.0, (base[1] + base[3]) / 2.0
    out = []
    for step in steps:
        if step.kind != "camera":
            continue
        a = step.args
        if len(a) >= 4:
            zoom, cx, cy, ms = float(a[0]), float(a[1]), float(a[2]), float(a[3])
        else:
            zoom, cx, cy, ms = float(a[0]), mid_x, mid_y, float(a[1])
        out.append({"t": step.start + offset, "dur": ms / 1000.0,
                    "zoom": zoom, "cx": cx, "cy": cy})
    return out


def contact_at(gestures, t):
    """0 while the finger is travelling, 1 while it is down, ramped between."""
    contact = 0.0
    for g in gestures:
        if g["t0"] - CONTACT_RAMP <= t <= g["t1"] + CONTACT_RAMP:
            if t < g["t0"]:
                contact = max(contact, (t - g["t0"] + CONTACT_RAMP) / CONTACT_RAMP)
            elif t <= g["t1"]:
                contact = 1.0
            else:
                contact = max(contact, 1.0 - (t - g["t1"]) / CONTACT_RAMP)
    return clamp(contact)


def pointer_at(gestures, t):
    """Where the finger is at time t, and how hard it is pressing.

    Inside a gesture the motion is linear, because `input`'s own interpolation
    is — easing here would drift away from the UI it is supposed to be pushing.
    Between gestures nothing is being touched, so the travel is eased instead.
    """
    first, last = gestures[0], gestures[-1]
    contact = contact_at(gestures, t)
    if t <= first["t0"]:
        return first["p0"][0], first["p0"][1], contact
    for i, g in enumerate(gestures):
        if t <= g["t1"]:
            u = clamp((t - g["t0"]) / max(g["t1"] - g["t0"], 1e-6))
            return (
                g["p0"][0] + (g["p1"][0] - g["p0"][0]) * u,
                g["p0"][1] + (g["p1"][1] - g["p0"][1]) * u,
                contact,
            )
        if i + 1 < len(gestures) and t < gestures[i + 1]["t0"]:
            nxt = gestures[i + 1]
            start, stop = g["t1"] + TRAVEL_PAD, nxt["t0"] - TRAVEL_PAD
            if stop <= start:
                start, stop = g["t1"], nxt["t0"]
            u = smoothstep((t - start) / max(stop - start, 1e-6))
            return (
                g["p1"][0] + (nxt["p0"][0] - g["p1"][0]) * u,
                g["p1"][1] + (nxt["p0"][1] - g["p1"][1]) * u,
                contact,
            )
    return last["p1"][0], last["p1"][1], contact


def ripples_at(gestures, t):
    """Age 0..1 of any tap ripple currently expanding."""
    ages = []
    for g in gestures:
        if g["kind"] in ("tap", "press") and 0.0 <= t - g["t0"] <= RIPPLE_SECONDS:
            ages.append((t - g["t0"]) / RIPPLE_SECONDS)
    return ages


EXIT_DROP = 0.55        # of a frame height, how far the hand falls on its way out


def pointer_alpha(gestures, t, settings):
    """How solid the hand is: it thins while dragging, and leaves at the end.

    A drag is the one moment the hand is carrying something the viewer needs to
    read, and the sprite sits right on top of it — the tile follows the
    fingertip and the hand hangs across it. Thinning the fill is what lets the
    label show through without moving the touch point off the thing it is
    holding.
    """
    alpha = 1.0
    drag_alpha = float(settings["dragalpha"])
    for g in gestures:
        if g["kind"] == "drag" and g["t0"] <= t <= g["t1"]:
            edge = min(t - g["t0"], g["t1"] - t)
            alpha = min(alpha, drag_alpha + (1.0 - drag_alpha) * (1.0 - clamp(edge / 0.18)))
    return alpha * (1.0 - exit_progress(gestures, t, settings))


def exit_progress(gestures, t, settings):
    """0 while the hand is still working, 1 once it has left the frame.

    The last thing in the clip is the result, and a hand parked over it — or
    worse, parked in the dead space it happened to stop in — is the viewer's eye
    going to the wrong place. So it withdraws, the way it would in life.
    """
    span = float(settings["exit"])
    if not gestures or span <= 0:
        return 0.0
    start = gestures[-1]["t1"] + TRAVEL_PAD
    return smoothstep((t - start) / span) if t > start else 0.0


def camera_at(keys, t, base):
    """Where the frame is looking at time t, as (zoom, centre) in device pixels."""
    zoom = 1.0
    cx, cy = (base[0] + base[2]) / 2.0, (base[1] + base[3]) / 2.0
    for k in keys:
        if t <= k["t"]:
            break
        u = smoothstep((t - k["t"]) / max(k["dur"], 1e-6))
        zoom += (k["zoom"] - zoom) * u
        cx += (k["cx"] - cx) * u
        cy += (k["cy"] - cy) * u
    return zoom, cx, cy


def crop_box(zoom, cx, cy, base, s):
    """The rectangle of the recording that fills the output, in source pixels.

    Kept at the base viewport's aspect, so a push-in is a crop and never a
    squash, and clamped inside that viewport — a centre near an edge slides the
    box rather than letting it hang off into nothing.
    """
    fx1, fy1, fx2, fy2 = (v * s for v in base)
    w, h = (fx2 - fx1) / zoom, (fy2 - fy1) / zoom
    x = clamp(cx * s - w / 2.0, fx1, fx2 - w)
    y = clamp(cy * s - h / 2.0, fy1, fy2 - h)
    return x, y, w, h


def to_output(px, py, box, s, out_w, out_h):
    """A device-pixel point, through the current crop, into output pixels."""
    x, y, w, h = box
    return (px * s - x) * (out_w / w), (py * s - y) * (out_h / h)


def _hand_parts(u):
    """A pointing hand as separate rounded fingers, back to front.

    Line art rather than a silhouette: each part is filled white over its own
    dark outline, and drawing them in order leaves the outlines showing between
    them, which is what makes the folded fingers read as fingers. A single
    merged blob does not — and with the index rising out of the middle of it,
    reads as a different gesture entirely.

    Origin is the fingertip, which is also the touch point. The hand hangs down
    and to the right, the way a right hand does, clear of what it is pressing.
    """
    # The index and the palm share a left edge and read as one continuous
    # stroke, which is what stops the finger looking like it rises out of the
    # middle of a fist. The other three are short curls resting on the palm,
    # drawn over it so the lines between them stay visible. There is no thumb:
    # in this style the left side is simply the palm's curve.
    return [
        (-0.30 * u, 1.30 * u, 1.72 * u, 3.30 * u, 0.86 * u),   # palm
        (1.24 * u, 1.38 * u, 1.66 * u, 1.98 * u, 0.21 * u),    # curled: little
        (0.78 * u, 1.20 * u, 1.22 * u, 1.88 * u, 0.22 * u),    # curled: ring
        (0.30 * u, 1.04 * u, 0.76 * u, 1.78 * u, 0.23 * u),    # curled: middle
        (-0.30 * u, 0.00 * u, 0.26 * u, 2.60 * u, 0.28 * u),   # index finger
    ]


def _draw_hand(d, cx, cy, u, stroke, ink, paper):
    """Each part outlined then filled, in order, so the joins stay visible."""
    for x0, y0, x1, y1, r in _hand_parts(u):
        d.rounded_rectangle(
            [cx + x0 - stroke, cy + y0 - stroke, cx + x1 + stroke, cy + y1 + stroke],
            radius=r + stroke, fill=ink,
        )
        if paper is not None:
            d.rounded_rectangle([cx + x0, cy + y0, cx + x1, cy + y1], radius=r, fill=paper)


def pointer_sprite(radius, contact, ripples):
    """A pointing hand that presses, with a ripple out of the fingertip.

    A bare ring reads as a mouse cursor from a 2005 screencast; the thing being
    demonstrated is a finger on a touchscreen, so it is drawn as one. White fill
    with a dark outline and a soft shadow, which is what keeps it legible over
    both the light and the dark shade.
    """
    from PIL import Image, ImageChops, ImageDraw, ImageFilter

    ss = 3
    reach = radius * 4.1
    size = int(reach * 2 * ss)
    u = radius * ss
    cx = cy = size / 2
    # Pressing squashes the hand slightly towards the fingertip, which reads as
    # contact without moving the touch point.
    u *= 1.0 - 0.06 * contact

    im = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)

    for age in ripples:
        r = radius * ss * (0.5 + 1.8 * smoothstep(age))
        fade = int(170 * (1.0 - age) ** 2)
        if fade > 2:
            d.ellipse([cx - r, cy - r, cx + r, cy + r],
                      outline=(255, 255, 255, fade), width=max(1, int(0.14 * radius * ss)))

    # Drawn upright and then rotated about the fingertip. A hand with one finger
    # straight up over a round palm is not read as pointing — the tilt is what
    # makes it a hand reaching in from off-screen.
    hand = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    _draw_hand(ImageDraw.Draw(hand), cx, cy, u, 0.075 * u, (26, 26, 30, 255),
               (255, 255, 255, 255))
    hand = hand.rotate(-10, resample=Image.BICUBIC, center=(cx, cy))

    # The shadow is the hand's own alpha, so it follows the outline rather than
    # a second guess at the silhouette.
    shadow = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    shadow.putalpha(hand.getchannel("A").point(lambda a: int(a * 0.45)))
    shadow = ImageChops.offset(shadow, int(0.09 * u), int(0.14 * u))
    im.alpha_composite(shadow.filter(ImageFilter.GaussianBlur(0.14 * u)))
    im.alpha_composite(hand)

    return im.resize((int(reach * 2), int(reach * 2)), Image.LANCZOS), reach


SPOT_IN, SPOT_OUT = 0.20, 0.26      # seconds for a spotlight to arrive and leave
SPOT_PULSE = 0.9                    # seconds per breath of the ring


def spotlight(frame, box, envelope, pulse, colour, scrim, dim):
    """Push everything but one control back, and ring it.

    The clip is telling someone which of thirteen tiles is theirs, and a
    recording of the right gesture does not do that — by the time the tile
    moves, whoever was still hunting for it has missed the answer. Dimming is
    the only thing that survives being watched once, at a third of life size,
    on a screen that already has thirteen other tiles on it.

    `dim` is the colour the surroundings go towards, and it is not always black:
    over a light shade, black at any strength that reads as emphasis also reads
    as a rendering fault. Fading towards white instead leaves the ringed tile
    the only saturated thing on screen, which is the same cue without the
    bruise.
    """
    from PIL import Image, ImageChops, ImageDraw, ImageFilter

    if envelope <= 0.01:
        return
    w, h = frame.size
    x1, y1, x2, y2 = box
    grow = 7.0 + 3.5 * pulse
    rect = [x1 - grow, y1 - grow, x2 + grow, y2 + grow]
    radius = max(4.0, min(x2 - x1, y2 - y1) / 2.0 + grow)

    # The hole is blurred before it is subtracted, so the dim falls off around
    # the tile instead of ending on a hard cut that reads as a second border.
    hole = Image.new("L", (w, h), 0)
    ImageDraw.Draw(hole).rounded_rectangle(rect, radius=radius, fill=255)
    veil = ImageChops.subtract(
        Image.new("L", (w, h), int(255 * scrim * envelope)),
        hole.filter(ImageFilter.GaussianBlur(12)),
    )
    frame.paste(dim, (0, 0), veil)

    ring = Image.new("L", (w, h), 0)
    ImageDraw.Draw(ring).rounded_rectangle(
        rect, radius=radius, outline=int(255 * envelope), width=max(2, int(w / 190)))
    frame.paste(colour, (0, 0), ring)


def composite(raw, mp4, decode, encode, geom, fps, plan, settings):
    """Draw the camera, the spotlights and the pointer, decoder to encoder.

    Frame by frame rather than an ffmpeg `overlay`: the filter can move an image
    along an expression but cannot change it, and the whole difficulty here is
    that the pointer has to *change* — press, lift, ripple — to be readable.

    The crop is here for the same reason and a stronger one: the pointer and the
    spotlights have to land on the picture after it moves, so the camera and the
    things drawn on top of it cannot be computed in two different places.
    """
    import math
    from PIL import Image

    src_w, src_h, out_w, out_h, scale, base = geom
    gestures, highlights, cameras = plan["gestures"], plan["highlights"], plan["cameras"]
    radius = plan["radius"]
    colour = tuple(int(v) for v in settings["spotcolor"].split(","))
    dim = tuple(int(v) for v in settings["spotdim"].split(","))
    scrim = float(settings["spotscrim"])

    reader = subprocess.Popen(
        ["ffmpeg", "-v", "error", "-i", str(raw), "-vf", decode,
         "-f", "rawvideo", "-pix_fmt", "rgb24", "-"],
        stdout=subprocess.PIPE,
    )
    writer = subprocess.Popen(
        ["ffmpeg", "-y", "-v", "error", "-f", "rawvideo", "-pix_fmt", "rgb24",
         "-s", f"{out_w}x{out_h}", "-r", str(fps), "-i", "-",
         *(["-vf", encode] if encode else []),
         "-c:v", "libx264", "-pix_fmt", "yuv420p", "-crf", "23",
         str(mp4)],
        stdin=subprocess.PIPE,
    )

    stride = src_w * src_h * 3
    index = 0
    while True:
        chunk = reader.stdout.read(stride)
        while len(chunk) < stride:
            more = reader.stdout.read(stride - len(chunk))
            if not more:
                break
            chunk += more
        if len(chunk) < stride:
            break
        t = index / fps
        frame = Image.frombytes("RGB", (src_w, src_h), chunk)

        zoom, cx, cy = camera_at(cameras, t, base)
        box = crop_box(zoom, cx, cy, base, scale)
        x, y, w, h = box
        frame = frame.resize((out_w, out_h), Image.LANCZOS, box=(x, y, x + w, y + h))

        for spot in highlights:
            if not spot["t0"] - SPOT_IN <= t <= spot["t1"] + SPOT_OUT:
                continue
            envelope = min(smoothstep((t - spot["t0"] + SPOT_IN) / SPOT_IN),
                           smoothstep((spot["t1"] + SPOT_OUT - t) / SPOT_OUT))
            bx1, by1 = to_output(spot["box"][0], spot["box"][1], box, scale, out_w, out_h)
            bx2, by2 = to_output(spot["box"][2], spot["box"][3], box, scale, out_w, out_h)
            pulse = 0.5 - 0.5 * math.cos(2 * math.pi * (t - spot["t0"]) / SPOT_PULSE)
            spotlight(frame, (bx1, by1, bx2, by2), envelope, pulse, colour, scrim, dim)

        if gestures:
            px, py, contact = pointer_at(gestures, t)
            x, y = to_output(px, py, box, scale, out_w, out_h)
            y += EXIT_DROP * out_h * exit_progress(gestures, t, settings)
            alpha = pointer_alpha(gestures, t, settings)
            if alpha > 0.01:
                sprite, reach = pointer_sprite(radius, contact, ripples_at(gestures, t))
                if alpha < 0.999:
                    sprite.putalpha(
                        sprite.getchannel("A").point(lambda a: int(a * alpha)))
                frame.paste(sprite, (int(x - reach), int(y - reach)), sprite)

        writer.stdin.write(frame.tobytes())
        index += 1

    reader.stdout.close()
    reader.wait()
    writer.stdin.close()
    if writer.wait() != 0:
        sys.exit("ffmpeg failed to encode the composited frames")


def loop_seam(clip, out, total, fade):
    """Cross-dissolve the clip's tail over its own head, so it loops with no join.

    The clip plays on repeat in a dialog. Fading to a colour marks the boundary
    but also puts a flat frame in the middle of a loop, and there is no colour
    that is right: the app has a dozen palettes and the surface behind the video
    is different in each. Blending the last `fade` seconds out over the first
    instead leaves nothing to see at the join at all.
    """
    body = total - fade
    subprocess.run(
        ["ffmpeg", "-y", "-v", "error", "-i", str(clip), "-filter_complex",
         f"[0]split[a][b];"
         f"[a]trim=0:{body:.3f},setpts=PTS-STARTPTS[main];"
         f"[b]trim={body:.3f}:{total:.3f},setpts=PTS-STARTPTS,"
         f"format=yuva420p,fade=t=out:st=0:d={fade:.3f}:alpha=1[tail];"
         f"[main][tail]overlay,format=yuv420p",
         "-c:v", "libx264", "-crf", "23", str(out)],
        check=True,
    )


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("script")
    ap.add_argument("--no-record", action="store_true",
                    help="re-render from the last recording instead of driving the device")
    args = ap.parse_args()

    settings, all_steps = parse(args.script)
    # Everything before a bare `record` line puts the device into the state the
    # demo starts from, un-recorded. A demo that changes what it demonstrates —
    # this one moves the tile it is telling you to move — cannot be run twice
    # without it.
    if any(s.kind == "record" for s in all_steps):
        cut = next(i for i, s in enumerate(all_steps) if s.kind == "record")
        setup, steps = all_steps[:cut], all_steps[cut + 1:]
    else:
        setup, steps = [], all_steps
    marks, boxes = {}, {}
    serial = settings["serial"]
    if not serial:
        sys.exit("no serial: set one in the script or in ANDROID_SERIAL")

    # Intermediates stay in the work directory. `install` is the one file that
    # ships, copied out at the end — res/ rejects a name like move_tile.raw.mp4
    # outright, so the two cannot share a directory.
    out = Path(settings["out"])
    out.parent.mkdir(parents=True, exist_ok=True)
    raw = out.with_suffix(".raw.mp4")

    # `screenrecord` left to itself picks a standard encoder size and pillarboxes
    # a tall screen into it, which silently breaks every coordinate below. A
    # fixed fraction of the display, rounded to even, keeps the aspect exactly.
    # `capture` is that fraction, and it is what a `camera` push-in eats into —
    # ask for too little and the zoomed frames are upscaled mush.
    size = adb(serial, "shell", "wm", "size", capture_output=True, text=True).stdout
    device_w, device_h = (int(v) for v in size.strip().split()[-1].split("x"))
    grab = float(settings["capture"])
    rec_w, rec_h = even(device_w * grab), even(device_h * grab)

    if not args.no_record:
        for step in setup:
            if step.kind == "locate":
                locate(serial, step.args[0], " ".join(step.args[1:]), marks, boxes)
                continue
            step.args = expand(step.args, marks)
            run_step(serial, step)
            print(f"  setup   {step.kind} {' '.join(step.args)}")
        if setup:
            time.sleep(1.0)

        duration = sum(
            int(s.args[-1]) / 1000.0 if s.kind in ("wait", "highlight") else 1.5
            for s in steps
        )
        limit = int(duration + 8)
        adb(serial, "shell", "rm", "-f", "/sdcard/uidemo.mp4", capture_output=True)
        rec = subprocess.Popen(
            ["adb", "-s", serial, "shell", "screenrecord", "--time-limit", str(limit),
             "--size", f"{rec_w}x{rec_h}",
             "--bit-rate", settings["bitrate"], "/sdcard/uidemo.mp4"],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        # Wait for the recorder to exist before timing anything against it.
        for _ in range(50):
            time.sleep(0.1)
            found = adb(serial, "shell", "pgrep", "-x", "screenrecord",
                        capture_output=True, text=True)
            if found.stdout.strip():
                break
        time.sleep(0.6)

        base = time.monotonic()
        for step in steps:
            if step.kind == "locate":
                locate(serial, step.args[0], " ".join(step.args[1:]), marks, boxes)
                step.start = step.end = time.monotonic()
                continue
            if step.kind == "highlight" and step.args[0].startswith("$"):
                step.box = boxes.get(step.args[0][1:])
            step.args = expand(step.args, marks)
            run_step(serial, step)
            step.start -= base
            step.end -= base
            print(f"  {step.start:6.2f}s  {step.kind} {' '.join(step.args)}")
        time.sleep(float(settings["tail"]))

        adb(serial, "shell", "pkill", "-INT", "-x", "screenrecord", capture_output=True)
        rec.wait(timeout=30)
        adb(serial, "pull", "/sdcard/uidemo.mp4", str(raw), check=True, capture_output=True)
        # Kept so --no-record can re-render with different overlay settings.
        # The arguments go in resolved, or a `$MARK` would have to be looked up
        # again against a screen that has since moved on.
        Path(str(out) + ".times").write_text(
            "\n".join(
                f"{s.start}\t{s.end}\t{' '.join(s.args)}"
                f"\t{','.join(str(v) for v in s.box) if s.box else ''}"
                for s in steps
            )
        )
    else:
        for step, line in zip(steps, Path(str(out) + ".times").read_text().splitlines()):
            start, end, args, box = line.split("\t")
            step.start, step.end, step.args = float(start), float(end), args.split()
            step.box = tuple(int(v) for v in box.split(",")) if box else None

    # The clip does not have to be a whole phone, and mostly should not be. Two
    # thirds of this screen is wallpaper below the tiles, and every pixel spent
    # on it is a pixel not spent on the grid — the dialog scales the clip to fit
    # a fixed box, so a shorter clip is a *bigger* one. `frame` is the part of
    # the display that is worth showing, and it sets the output aspect.
    if settings["frame"]:
        base = tuple(float(v) for v in settings["frame"].split())
    else:
        base = (0.0, 0.0, float(device_w), float(device_h))
    base_w, base_h = base[2] - base[0], base[3] - base[1]

    out_w = even(int(settings["width"]) or rec_w)
    out_h = even(round(out_w * base_h / base_w))
    scale = rec_w / float(device_w)
    fps = int(settings["fps"])

    # `screenrecord` emits a frame only when the screen changes, so a demo that
    # ends on a still — this one ends showing where the tile landed — simply has
    # no tail in the file. Cloning the last frame puts it back. Gaps *between*
    # changes survive, because those frames carry their true timestamps, which
    # is why the pointer still lines up.
    # The container is longer than the picture: `screenrecord` runs on until it
    # is killed and pads the track to that length, so a recording that stopped
    # changing at 12.3 s can be declared 14.4 s long and end on two seconds of
    # frozen frame. Cut to the last frame that actually carries a picture and
    # let `hold` be the only tail there is.
    stamps = subprocess.run(
        ["ffprobe", "-v", "error", "-select_streams", "v",
         "-show_entries", "frame=pts_time", "-of", "csv=p=0", str(raw)],
        capture_output=True, text=True, check=True,
    ).stdout.replace(",", " ").split()
    last_frame = max(float(s) for s in stamps if s)

    trim = float(settings["trim"])
    # No `scale` here: the compositor is given the recording at its own size and
    # does the crop and the resize itself, because the pointer and the
    # spotlights have to be placed with the same camera that moved the picture.
    decode = (
        f"trim=start={trim}:end={last_frame + 1.0 / fps:.3f},setpts=PTS-STARTPTS,"
        f"fps={fps},"
        f"tpad=stop_mode=clone:stop_duration={settings['hold']}"
    )
    total = last_frame - trim + float(settings["hold"])
    seam = float(settings["loopfade"])
    fade_in, fade_out = float(settings["fadein"]), float(settings["fadeout"])
    # Fading to a colour is the fallback, for a clip that is not looping. A
    # looping one gets `loopfade` instead, which has no colour in it.
    encode = ""
    if not seam and (fade_in or fade_out):
        encode = (
            f"fade=t=in:st=0:d={fade_in}:color={settings['fadecolor']},"
            f"fade=t=out:st={total - fade_out:.3f}:d={fade_out}:"
            f"color={settings['fadecolor']}"
        )

    mp4 = out.with_suffix(".mp4")
    stage = out.with_suffix(".seam.mp4") if seam else mp4
    composite(
        raw, stage, decode, encode,
        (rec_w, rec_h, out_w, out_h, scale, base), fps,
        {
            "gestures": gestures_of(steps, settings),
            "highlights": highlights_of(steps, settings),
            "cameras": cameras_of(steps, settings, base),
            "radius": int(settings["finger"]),
        },
        settings,
    )
    if seam:
        loop_seam(stage, mp4, total, seam)
    webp = out.with_suffix(".webp")
    subprocess.run(
        ["ffmpeg", "-y", "-loglevel", "error", "-i", str(mp4),
         "-vcodec", "libwebp", "-lossless", "0", "-q:v", "62", "-loop", "0",
         "-preset", "picture", "-an", str(webp)], check=True,
    )
    print(f"\n{mp4}  {mp4.stat().st_size // 1024} KB")
    print(f"{webp}  {webp.stat().st_size // 1024} KB")
    if settings["install"]:
        target = Path(settings["install"])
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(mp4.read_bytes())
        print(f"-> {target}")


if __name__ == "__main__":
    main()
