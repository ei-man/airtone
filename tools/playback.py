#!/usr/bin/env python3
"""Exercise the installed app through Android's UI. See tools/playback.md."""

import argparse
import time
from contextlib import nullcontext

import ui


def wait_for(*labels, timeout=30):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        nodes = ui.screen(serial)
        matches = [ui.find(nodes, label, exact=True) for label in labels]
        if all(len(found) == 1 for found in matches):
            return [found[0] for found in matches]
    ui.print_screen(nodes, serial)
    raise AssertionError(f"Expected one of each control: {labels}")


def shell(*args):
    return ui.adb(["shell", *args], serial).decode()


def tap(node):
    x, y = node.nearest_clickable().centre
    shell("input", "tap", str(x), str(y))


def consent():
    if not automatic:
        print("Accept the sharing prompt on Android if shown.")
        wait_for("Stop playing to " + first, timeout=90)
        return
    for _ in range(7):
        nodes = ui.screen(serial)
        if ui.find(nodes, "Stop playing to " + first, exact=True):
            return
        for label in ["Continue", "Share screen", "Share entire screen", "Share one app"]:
            found = ui.find(nodes, label, exact=True)
            if found:
                tap(found[0])
                break
    raise AssertionError("Streaming did not start after consent")


def volume(name, fraction):
    slider, = wait_for("Volume for " + name)
    x, y, right, bottom = slider.bounds
    shell("input", "tap", str(round(x + (right - x) * fraction)), str((y + bottom) // 2))


def verify(message, *active):
    print(message)
    if pair:
        time.sleep(2)
        return shairport.listen(pair, active)
    if input("Does that match what you hear? [y/N] ").lower() != "y":
        raise AssertionError(message)


def playback():
    a, b = pair or (first, second)
    print("Discover both speakers")
    wait_for("Start playing to " + first, "Start playing to " + second)
    level = 0.55 if pair else 0.21
    volume(first, level)
    volume(second, level)
    start, = wait_for("Start playing to " + first)
    tap(start)
    consent()
    verify("Only the first speaker plays", a)

    add, = wait_for("Also play on " + second)
    tap(add)
    wait_for("Stop playing to " + first, "Stop playing to " + second)
    before = verify("Both play the same sound in sync", a, b)

    if args.volume:
        volume(first, 0.8 if pair else 0.12)
        changed = verify("First gets louder, second unchanged" if pair else
                         "First gets quieter, second unchanged", a, b)
        if pair and not (changed[a] > 1.5 * before[a] and 0.85 < changed[b] / before[b] < 1.15):
            raise AssertionError("Individual volume failed")
        volume("all speakers", 0.35 if pair else 0.09)
        group = verify("Both get quieter", a, b)
        if pair and not all(group[s] < 0.8 * changed[s] for s in pair):
            raise AssertionError("Group volume failed")

    if args.recovery:
        print("Waiting for the first speaker to lose its connection")
        with a.offline():
            deadline = time.monotonic() + 70
            while not ui.find(ui.screen(serial), "Reconnecting"):
                if time.monotonic() > deadline:
                    raise AssertionError("Missing reconnect indication")
            verify("Second keeps playing through the outage", b)
        deadline = time.monotonic() + 60
        while ui.find(ui.screen(serial), "Reconnecting"):
            if time.monotonic() > deadline:
                raise AssertionError("Speaker did not reconnect")
        verify("Both play in sync after recovery", a, b)

    remove, = wait_for("Stop playing to " + first)
    tap(remove)
    wait_for("Also play on " + first, "Stop playing to " + second)
    verify("Only the second keeps playing", b)
    stop, = wait_for("Stop playing to " + second)
    tap(stop)
    wait_for("Start playing to " + first, "Start playing to " + second)
    verify("Both are silent")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    target = parser.add_mutually_exclusive_group(required=True)
    target.add_argument("--network", help="Docker network reachable from Android")
    target.add_argument("--speakers", nargs=2, metavar=("FIRST", "SECOND"))
    parser.add_argument("--repeat", type=int, default=1)
    parser.add_argument("--volume", action="store_true")
    parser.add_argument("--recovery", action="store_true")
    args = parser.parse_args()
    serial = args.serial
    automatic = args.network and serial.startswith("emulator-")
    if args.repeat < 1 or (args.recovery and not args.network):
        parser.error("Use a positive repeat count. Recovery requires Docker.")
    if args.speakers and len(set(args.speakers)) != 2:
        parser.error("Choose two distinct speakers.")
    if args.network:
        import shairport
    with shairport.speakers(args.network) if args.network else nullcontext() as pair:
        first, second = [s.name for s in pair] if pair else args.speakers
        try:
            for activity in ("com.airtone.test/.TestMusic", "com.airtone/.MainActivity"):
                result = shell("am", "start", "-W", "-n", activity)
                if "Status: ok" not in result:
                    raise RuntimeError(result)
            for iteration in range(args.repeat):
                print("Run", iteration + 1)
                playback()
        finally:
            shell("am", "force-stop", "com.airtone.test")
            shell("am", "force-stop", "com.airtone")
    print("PASS")
