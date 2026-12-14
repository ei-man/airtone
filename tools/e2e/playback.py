#!/usr/bin/env python3
"""Run PlaybackTest against Docker or two named speakers. See README.md."""

import argparse
import socket
import subprocess
import time
from contextlib import nullcontext

import soak

SCENARIOS = ["keepSharing", "freshInstall", "playback", "calibration", "savedGroup", "cancelAndRetry", "phoneVolume", "background", "switchSource", "recovery"]
PROMPTS = {
    "first": "Only the first speaker plays",
    "sync": "Both play in sync",
    "individual": "Only the first gets quieter",
    "group": "Both get quieter",
    "second": "Only the second plays",
    "silent": "Both are silent",
}


def listen(request):
    if request == "first" and args.airplay2:
        pid = adb("shell", "pidof", args.package)
        log = adb("logcat", "-d", "--pid", pid, "-s", "AirTone:I")
        negotiated = [line for line in log.splitlines() if "negotiated ALAC over AirPlay" in line]
        if not negotiated or "over AirPlay 2" not in negotiated[-1]:
            raise AssertionError("First speaker did not negotiate AirPlay 2")
    if input(PROMPTS[request] + "? [y/N] ").lower() != "y":
        raise AssertionError(PROMPTS[request])
    return "OK"


def adb(*command):
    return subprocess.check_output(["adb", "-s", args.serial, *command], text=True, timeout=30).strip()


def run(test, server, names, verify, pair):
    start = time.monotonic()
    print(f"Running {test}")
    for pitch in (["low", "high"] if test == "switchSource" else ["low"]):
        adb("shell", "am", "start", "-W", "-n", f"com.airtone.music.{pitch}/com.airtone.test.TestMusic")
    command = ["adb", "-s", args.serial, "shell", "am", "instrument", "-w",
               "-e", "scenario", test,
               "-e", "soakSeconds", str(args.soak),
               "-e", "receiverPort", str(server.getsockname()[1]),
               "-e", "physical", str(bool(args.speakers)).lower(),
               "-e", "emulator", str(args.serial.startswith("emulator-")).lower(),
               "-e", "class", f"com.airtone.PlaybackTest#{test}",
               f"{args.package}.test/androidx.test.runner.AndroidJUnitRunner"]
    with subprocess.Popen(command, stdout=subprocess.PIPE, text=True) as process:
        while process.poll() is None:
            if time.monotonic() - start > 200 + args.soak and args.network:
                process.kill()
                raise TimeoutError(test)
            try:
                client, _ = server.accept()
            except TimeoutError:
                continue
            with client:
                client.settimeout(5)
                with client.makefile() as stream:
                    request = stream.readline().strip()
                try:
                    if request == "names":
                        result = "\t".join(names)
                    elif request == "soak":
                        result = soak.monitor(args.soak, adb, pair, args.package)
                    else:
                        result = verify(request)
                except (AssertionError, subprocess.SubprocessError) as error:
                    result = f"FAIL {error}"
                client.sendall((result + "\n").encode())
                print(f"  {time.monotonic()-start:5.1f}s {request} {result}")
        output = process.stdout.read()
        if process.returncode or "OK (1 test)" not in output:
            raise SystemExit(output or f"{test} failed")
    print(f"PASS {test} {time.monotonic()-start:.1f}s")


def suite(pair, server):
    names = [s.name for s in pair] if pair else args.speakers
    verify = shairport.Listener(pair) if pair else listen
    server.bind(("127.0.0.1", 0))
    server.listen()
    server.settimeout(.2)
    port = f"tcp:{server.getsockname()[1]}"
    adb("reverse", port, port)
    try:
        while True:
            for test in args.tests * args.repeat:
                try:
                    run(test, server, names, verify, pair)
                finally:
                    for package in ["com.airtone.music.high", "com.airtone.music.low", args.package]:
                        adb("shell", "am", "force-stop", package)
            if not args.watch or input("Enter to rebuild and repeat, q to quit: "):
                break
            subprocess.run(["tools/e2e/emulator.sh", "--refresh"], check=True)
    finally:
        adb("reverse", "--remove", port)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--package", default="com.airtone", choices=["com.airtone", "com.airtone.foss"])
    target = parser.add_mutually_exclusive_group(required=True)
    target.add_argument("--network")
    target.add_argument("--speakers", nargs=2)
    parser.add_argument("--airplay2", action="store_true", help="Require AirPlay 2 on the first physical speaker")
    parser.add_argument("--mode", choices=["airplay", "mixed", "dlna"], default="airplay")
    parser.add_argument("--watch", action="store_true")
    parser.add_argument("--soak", type=int, default=0, metavar="SECONDS")
    parser.add_argument("--repeat", type=int, default=1)
    parser.add_argument("tests", nargs="*", default=["playback"])
    args = parser.parse_args()
    if args.repeat < 1 or set(args.tests) - set(SCENARIOS):
        parser.error(f"Choose a positive repeat count and scenarios from {SCENARIOS}")
    if args.speakers and (len(set(args.speakers)) != 2 or set(args.tests) != {"playback"}):
        parser.error("Choose two distinct speakers for playback")
    if "calibration" in args.tests and args.mode == "airplay":
        parser.error("calibration needs --mode mixed or --mode dlna")
    if args.soak and (not 1 <= args.soak <= 86400 or args.tests != ["playback"]):
        parser.error("--soak requires playback and 1 to 86400 seconds")
    if args.airplay2 and not args.speakers:
        parser.error("--airplay2 needs a real AirPlay 2 speaker")
    if args.watch and (args.serial != "emulator-5582" or args.speakers):
        parser.error("--watch runs one emulator")
    if args.network:
        import shairport
    with shairport.speakers(args.network, args.mode) if args.network else nullcontext() as pair, socket.socket() as server:
        suite(pair, server)
