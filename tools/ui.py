#!/usr/bin/env python3
"""Drive and read the phone's UI through the accessibility tree, not pixels.

Everything here is available from `adb` directly. What this adds is doing a
whole interaction in *one* invocation: locating a control, tapping it, waiting
for the screen to settle and reporting what the screen became. Done by hand
that is four or five round trips, each one a separate command whose output has
to be read before the next can be written, and the reading is what costs the
time — not adb, which answers a dump in about two and a half seconds.

Two things it does that a hand-rolled `uiautomator dump | grep` does not:

- **Dumps over `exec-out` to stdout**, never to `/sdcard/ui.xml`. A dump can
  fail — "could not get idle state" whenever something on screen is still
  animating — and the file form then leaves the *previous* dump in place and
  says nothing, so the next grep answers confidently about a screen that is no
  longer there. With nothing written down there is nothing stale to read: a
  failed dump is visibly a failed dump, and gets retried here.
- **Taps the nearest clickable ancestor of what matched.** In Compose the
  string you can see belongs to a `Text` deep inside the thing that actually
  handles the click, so matching a speaker's name finds a node that is not
  itself clickable. Walking up from it means `ui.py tap "Study speaker"` hits
  the card, which is what was meant.
- **Scrolls to look for what is not on screen.** A dump holds only what is
  rendered, so anything below the fold does not exist as far as matching is
  concerned — the buffer depth settings are never in the first dump of the
  settings screen. `--no-scroll` turns this off.

Matching is a case-insensitive substring of the node's text, its
content-desc, or its resource-id, so a `testTag` in the app (see
`AirToneTheme`, which turns tags into resource-ids) and a piece of visible
prose are searched for the same way. Prefer the tag: prose gets rewritten.

    tools/ui.py                          # what is on screen now
    tools/ui.py find speaker             # every node matching, with tap points
    tools/ui.py tap session_action       # tap it, then report the new screen
    tools/ui.py wait "Streaming to"      # block until it appears
    tools/ui.py type Password hunter2    # tap a field and type into it
    tools/ui.py back
    tools/ui.py dump                     # the raw XML, for grepping

Ambiguity is an error rather than a guess, because tapping the wrong speaker
looks exactly like a bug in the app. The error lists the candidates with the
`--index` that would pick each one.

Needs a device: `export ANDROID_SERIAL=$(./tools/adb_wifi.sh)`.
"""

import argparse
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

BOUNDS_RE = re.compile(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]")

# A dump taken while a transition is still running fails outright. Retrying is
# almost always enough, and is why nothing is ever written to /sdcard.
DUMP_ATTEMPTS = 4
DUMP_RETRY_DELAY = 0.4

# How long a tap is given to change something before the screen is reported as
# unchanged. Long enough for a screen transition, short enough that a toggle
# that genuinely did nothing is not waited on.
SETTLE_TIMEOUT = 2.5
SETTLE_POLL = 0.25

SCREEN_NODE_LIMIT = 60

# Swipes allowed while looking for something below the fold. Six covers the
# longest screen here — settings with technical details switched on.
MAX_SWIPES = 6


class UiError(Exception):
    pass


class Node:
    __slots__ = ("attrs", "parent")

    def __init__(self, attrs, parent):
        self.attrs = attrs
        self.parent = parent

    def attr(self, name):
        return self.attrs.get(name, "")

    @property
    def clickable(self):
        return self.attr("clickable") == "true"

    @property
    def tag(self):
        """The resource-id without its package, which is what a testTag was."""
        rid = self.attr("resource-id")
        return rid.rsplit("/", 1)[-1] if rid else ""

    @property
    def bounds(self):
        m = BOUNDS_RE.fullmatch(self.attr("bounds"))
        if not m:
            return None
        return tuple(int(g) for g in m.groups())

    @property
    def centre(self):
        b = self.bounds
        if b is None:
            return None
        x1, y1, x2, y2 = b
        if x2 <= x1 or y2 <= y1:
            return None
        return ((x1 + x2) // 2, (y1 + y2) // 2)

    def label(self):
        text = self.attr("text")
        desc = self.attr("content-desc")
        parts = []
        if text:
            parts.append(f'"{text}"')
        if desc and desc != text:
            parts.append(f"[{desc}]")
        if self.tag:
            parts.append(f"#{self.tag}")
        if not parts:
            parts.append(self.attr("class").rsplit(".", 1)[-1] or "?")
        return " ".join(parts)

    def describe(self):
        flags = []
        if self.clickable:
            flags.append("clickable")
        if self.attr("checked") == "true":
            flags.append("checked")
        elif self.attr("checkable") == "true":
            flags.append("unchecked")
        if self.attr("selected") == "true":
            flags.append("selected")
        if self.attr("enabled") == "false":
            flags.append("disabled")
        centre = self.centre
        where = f"({centre[0]},{centre[1]})" if centre else "offscreen"
        suffix = f"  {' '.join(flags)}" if flags else ""
        return f"{self.label()}{suffix}  {where}"

    def nearest_clickable(self):
        """Self, or the closest ancestor that handles a tap.

        A Compose `Text` inside a clickable `Card` is the common case; without
        this, tapping the name of a speaker would tap a node with no action on
        it. Falls back to the node itself so a tap is still attempted at a
        sensible point rather than refused.
        """
        node = self
        while node is not None:
            if node.clickable and node.centre:
                return node
            node = node.parent
        return self


def adb_argv(serial):
    argv = ["adb"]
    if serial:
        argv += ["-s", serial]
    return argv


def adb(args, serial, capture=True):
    try:
        result = subprocess.run(
            adb_argv(serial) + args,
            capture_output=capture,
            timeout=30,
        )
    except FileNotFoundError:
        raise UiError("adb is not on PATH.")
    except subprocess.TimeoutExpired:
        raise UiError(f"adb {' '.join(args)} timed out.")
    if result.returncode != 0:
        err = (result.stderr or b"").decode("utf-8", "replace").strip()
        raise UiError(f"adb {' '.join(args)} failed: {err or result.returncode}")
    return result.stdout or b""


def dump_xml(serial):
    last = ""
    for attempt in range(DUMP_ATTEMPTS):
        raw = adb(["exec-out", "uiautomator", "dump", "/dev/tty"], serial)
        text = raw.decode("utf-8", "replace").replace("\r", "")
        start = text.find("<hierarchy")
        end = text.rfind("</hierarchy>")
        if start >= 0 and end > start:
            return text[start : end + len("</hierarchy>")]
        last = text.strip()
        time.sleep(DUMP_RETRY_DELAY)
    raise UiError(
        f"no hierarchy after {DUMP_ATTEMPTS} attempts; uiautomator said: {last!r}\n"
        "A dump fails while the screen is still animating. If it never "
        "succeeds, check the screen is on and unlocked."
    )


def parse(xml_text):
    """Flatten the hierarchy, keeping a parent link on every node."""
    root = ET.fromstring(xml_text)
    nodes = []

    def walk(element, parent):
        node = parent
        if element.tag == "node":
            node = Node(element.attrib, parent)
            nodes.append(node)
        for child in element:
            walk(child, node)

    walk(root, None)
    return nodes


def screen(serial):
    return parse(dump_xml(serial))


def signature(nodes):
    """What has to change for the screen to count as having changed.

    Includes the check and selection state, so a switch flipping in place
    registers even though no text moved.
    """
    return tuple(
        (
            n.attr("resource-id"),
            n.attr("text"),
            n.attr("content-desc"),
            n.attr("checked"),
            n.attr("selected"),
            n.attr("bounds"),
        )
        for n in nodes
    )


def matches(node, needle, exact):
    fields = (
        node.attr("text"),
        node.attr("content-desc"),
        node.attr("resource-id"),
        node.tag,
    )
    if exact:
        return any(field == needle for field in fields if field)
    lowered = needle.lower()
    return any(lowered in field.lower() for field in fields if field)


def find(nodes, needle, exact=False):
    return [n for n in nodes if matches(n, needle, exact)]


def interesting(nodes):
    """The nodes worth printing: anything labelled, anything tappable.

    Deliberately not "anything with a resource-id" — SystemUI alone puts a
    dozen ids on invisible full-screen containers, and they bury the handful
    of lines that say what the screen is. A tagged container is still found by
    `find`, which searches everything.
    """
    return [
        node
        for node in nodes
        if node.attr("text") or node.attr("content-desc") or node.clickable
    ]


def print_screen(nodes, serial, header=True):
    if header:
        activity = current_activity(serial)
        if activity:
            print(f"# {activity}")
    shown = interesting(nodes)
    for index, node in enumerate(shown[:SCREEN_NODE_LIMIT]):
        print(f"[{index}] {node.describe()}")
    if len(shown) > SCREEN_NODE_LIMIT:
        print(f"… {len(shown) - SCREEN_NODE_LIMIT} more; use `find` to narrow.")
    if not shown:
        print("(nothing labelled on screen — locked, or the display is off?)")


def current_activity(serial):
    """Cheap orientation — a quarter of a second, against a dump's two and a half."""
    try:
        # `; true` because grep exits 1 when nothing matches — on the keyguard
        # there is no resumed activity at all, and that is not an error worth
        # failing the whole command over.
        out = adb(
            [
                "shell",
                "dumpsys activity activities | grep -m1 -E "
                "'topResumedActivity|mResumedActivity'; true",
            ],
            serial,
        )
    except UiError:
        return ""
    text = out.decode("utf-8", "replace")
    m = re.search(r"u0 (\S+)", text)
    return m.group(1) if m else ""


def scrollable(nodes):
    """The biggest scrolling container on screen, if there is one."""
    best = None
    best_area = 0
    for node in nodes:
        if node.attr("scrollable") != "true":
            continue
        bounds = node.bounds
        if bounds is None:
            continue
        x1, y1, x2, y2 = bounds
        area = (x2 - x1) * (y2 - y1)
        if area > best_area:
            best, best_area = node, area
    return best


def swipe(serial, container, towards):
    """One scroll of [container]. `towards` is "down" for later content.

    The swipe stays inside the container rather than spanning the screen, so it
    works for a list occupying only part of it, and short of the container's
    own edges to stay clear of the back gesture.
    """
    x1, y1, x2, y2 = container.bounds
    mid_x = (x1 + x2) // 2
    near = y1 + (y2 - y1) * 3 // 10
    far = y1 + (y2 - y1) * 7 // 10
    start_y, end_y = (far, near) if towards == "down" else (near, far)
    adb(
        ["shell", "input", "swipe", str(mid_x), str(start_y), str(mid_x), str(end_y), "250"],
        serial,
    )
    time.sleep(SETTLE_POLL)


def search(serial, needle, exact, scroll=True):
    """Look for [needle], scrolling the screen to find it if it is not here.

    A dump only ever contains what is currently rendered, so anything off the
    fold — the buffer depth settings, a speaker far down a long list — simply
    does not exist as far as matching is concerned. Without this, every one of
    those costs a scroll issued by hand and another dump read back, which is
    the round trip this whole tool exists to remove.

    Scrolling back to the top before scanning down, rather than only scanning
    down from wherever the screen happens to be, is not caution: a screen left
    part-scrolled by the previous command has controls *above* it, and looking
    only downward walks away from them. That failure is a confusing one,
    because the tool reports the thing as absent while it is plainly on the
    screen a moment earlier.

    A swipe that changes nothing means that end has been reached.
    """
    nodes = screen(serial)
    found = find(nodes, needle, exact)
    if found or not scroll:
        return nodes, found

    for towards in ("up", "down"):
        for _ in range(MAX_SWIPES):
            container = scrollable(nodes)
            if container is None:
                return nodes, []
            before = signature(nodes)
            swipe(serial, container, towards)
            nodes = screen(serial)
            found = find(nodes, needle, exact)
            if found:
                return nodes, found
            if signature(nodes) == before:
                break  # That end reached; carry on in the other direction.
    return nodes, []


def resolve_target(nodes, found, needle, index):
    """One tappable node, or an error that says how to disambiguate."""
    if not found:
        candidates = interesting(nodes)[:25]
        listing = "\n".join(f"  {n.describe()}" for n in candidates)
        raise UiError(
            f"nothing matching {needle!r}, having scrolled to the end. "
            f"What is on screen now:\n{listing}"
        )

    targets = []
    for node in found:
        target = node.nearest_clickable()
        if target.centre is None:
            continue
        if not any(t.attrs is target.attrs for t in targets):
            targets.append(target)

    if not targets:
        raise UiError(f"{needle!r} matched {len(found)} node(s), none with a tappable area.")
    if index is not None:
        if index >= len(targets):
            raise UiError(f"--index {index} out of range; {len(targets)} target(s) matched.")
        return targets[index]
    if len(targets) > 1:
        listing = "\n".join(f"  --index {i}  {t.describe()}" for i, t in enumerate(targets))
        raise UiError(
            f"{needle!r} matches {len(targets)} tappable nodes; pick one:\n{listing}"
        )
    return targets[0]


def settle(serial, before):
    """Wait for the screen to stop being the one we just tapped on."""
    deadline = time.monotonic() + SETTLE_TIMEOUT
    nodes = None
    while time.monotonic() < deadline:
        time.sleep(SETTLE_POLL)
        try:
            nodes = screen(serial)
        except UiError:
            continue  # Mid-transition dumps fail; that is itself a change.
        if signature(nodes) != before:
            return nodes, True
    return nodes, False


def cmd_screen(args, serial):
    print_screen(screen(serial), serial)
    return 0


def cmd_dump(args, serial):
    print(dump_xml(serial))
    return 0


def cmd_find(args, serial):
    nodes, found = search(serial, args.matcher, args.exact, not args.no_scroll)
    if not found:
        print(f"nothing matching {args.matcher!r}.")
        return 1
    for index, node in enumerate(found):
        target = node.nearest_clickable()
        via = "" if target.attrs is node.attrs else f"  -> taps {target.label()}"
        print(f"[{index}] {node.describe()}{via}")
    return 0


def cmd_tap(args, serial):
    nodes, found = search(serial, args.matcher, args.exact, not args.no_scroll)
    target = resolve_target(nodes, found, args.matcher, args.index)
    if target.attr("enabled") == "false":
        print(f"warning: {target.label()} is disabled; tapping anyway.", file=sys.stderr)
    x, y = target.centre
    print(f"tap {target.label()} at ({x},{y})")
    adb(["shell", "input", "tap", str(x), str(y)], serial)

    after, changed = settle(serial, signature(nodes))
    if after is None:
        print("screen could not be read after the tap.")
        return 1
    print("--- changed ---" if changed else "--- unchanged ---")
    print_screen(after, serial)
    return 0


def cmd_wait(args, serial):
    deadline = time.monotonic() + args.timeout
    while True:
        try:
            nodes = screen(serial)
        except UiError:
            nodes = []
        found = find(nodes, args.matcher, args.exact) if nodes else []
        if found:
            for node in found:
                print(node.describe())
            return 0
        if time.monotonic() >= deadline:
            print(f"{args.matcher!r} did not appear within {args.timeout:g}s. On screen:")
            if nodes:
                print_screen(nodes, serial, header=False)
            return 1
        time.sleep(SETTLE_POLL)


def cmd_type(args, serial):
    nodes, found = search(serial, args.matcher, args.exact, not args.no_scroll)
    target = resolve_target(nodes, found, args.matcher, args.index)
    x, y = target.centre
    adb(["shell", "input", "tap", str(x), str(y)], serial)
    time.sleep(0.3)
    # `input text` splits on spaces, so they travel as %s. Anything else is
    # passed through a single-quoted shell word.
    escaped = args.text.replace(" ", "%s").replace("'", r"'\''")
    adb(["shell", "input", "text", f"'{escaped}'"], serial)
    print(f"typed into {target.label()}")
    print_screen(screen(serial), serial)
    return 0


def cmd_back(args, serial):
    before = signature(screen(serial))
    adb(["shell", "input", "keyevent", "KEYCODE_BACK"], serial)
    after, changed = settle(serial, before)
    if after is None:
        print("screen could not be read after back.")
        return 1
    print("--- changed ---" if changed else "--- unchanged ---")
    print_screen(after, serial)
    return 0


def pick_serial(explicit):
    if explicit:
        return explicit
    from_env = os.environ.get("ANDROID_SERIAL")
    if from_env:
        return from_env
    # Left to adb to decide, which it will refuse to do with an emulator also
    # attached — the error it prints then says exactly that, so it is a better
    # message than one invented here.
    return None


def main(argv=None):
    # Shared options are defined on the top-level parser *and* on every
    # subcommand, so `ui.py -e tap Gym` and `ui.py tap -e Gym` both work.
    # Suppressed defaults are what makes that safe: without them argparse would
    # have the subparser overwrite an option given before the subcommand with
    # its own default, silently dropping it.
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument(
        "-s", "--serial", default=argparse.SUPPRESS,
        help="adb target; defaults to $ANDROID_SERIAL",
    )
    common.add_argument(
        "-e", "--exact", action="store_true", default=argparse.SUPPRESS,
        help="match the whole field, not a substring",
    )
    common.add_argument(
        "-i", "--index", type=int, default=argparse.SUPPRESS,
        help="pick one of several matches (see the error listing)",
    )
    common.add_argument(
        "--no-scroll", action="store_true", default=argparse.SUPPRESS,
        help="do not scroll looking for a match; only what is rendered now",
    )

    parser = argparse.ArgumentParser(
        parents=[common],
        description=__doc__.split("\n\n")[0],
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    sub = parser.add_subparsers(dest="command")

    sub.add_parser("screen", parents=[common], help="what is on screen now (the default)")
    sub.add_parser("dump", parents=[common], help="the raw hierarchy XML")
    sub.add_parser("back", parents=[common], help="press back, then report the screen")

    p_find = sub.add_parser("find", parents=[common], help="list matching nodes")
    p_find.add_argument("matcher")

    p_tap = sub.add_parser("tap", parents=[common], help="tap the match, then report the screen")
    p_tap.add_argument("matcher")

    p_wait = sub.add_parser("wait", parents=[common], help="block until the match appears")
    p_wait.add_argument("matcher")
    p_wait.add_argument("--timeout", type=float, default=20.0)

    p_type = sub.add_parser("type", parents=[common], help="tap a field and type into it")
    p_type.add_argument("matcher")
    p_type.add_argument("text")

    args = parser.parse_args(argv)
    for name, default in (
        ("serial", None), ("exact", False), ("index", None), ("no_scroll", False),
    ):
        if not hasattr(args, name):
            setattr(args, name, default)
    handlers = {
        None: cmd_screen,
        "screen": cmd_screen,
        "dump": cmd_dump,
        "find": cmd_find,
        "tap": cmd_tap,
        "wait": cmd_wait,
        "type": cmd_type,
        "back": cmd_back,
    }
    try:
        return handlers[args.command](args, pick_serial(args.serial))
    except UiError as error:
        print(f"error: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
