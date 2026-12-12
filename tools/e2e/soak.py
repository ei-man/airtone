"""Sample receiver output and AirTone's session diagnostics throughout one continuous stream."""

import re
import time


def monitor(seconds, adb, pair):
    if pair:
        from shairport import check_sync, sweep_level
    start = next_report = time.monotonic()
    deadline = start + seconds
    previous = [s.size() for s in pair or ()]
    failures = 0
    lost = None
    offsets = []
    memory = []
    while time.monotonic() < deadline:
        time.sleep(1)
        now = time.monotonic()
        if pair:
            try:
                for i, speaker in enumerate(pair):
                    end = speaker.size()
                    if end == previous[i]:
                        raise AssertionError(f"{speaker.name} stopped")
                    previous[i] = end
                    sweep_level(speaker.samples(end), "low")
                offsets.append(check_sync(pair))
                if lost is not None:
                    print(f"Recovered after {now - lost:.1f}s")
                    lost = None
            except AssertionError as error:
                if lost is None:
                    print(f"At {now - start:.1f}s: {error}")
                    lost = now
                    failures += 1
        if now >= next_report or time.monotonic() >= deadline:
            report = adb("shell", "dumpsys", "meminfo", "com.airtone")
            pss = re.search(r"TOTAL PSS:\s+(\d+)", report)
            if not pss:
                raise AssertionError("Missing AirTone process memory reading")
            memory.append(int(pss[1]) / 1024)
            pid = adb("shell", "pidof", "com.airtone")
            log = adb("logcat", "-d", "--pid", pid, "-s", "AirTone:I")
            health = [line.split("HEALTH ")[1] for line in log.splitlines() if "HEALTH t=" in line]
            print(f"{now-start:.0f}s PSS={memory[-1]:.1f} MiB", health[-1] if health else "")
            next_report = now + 30
    if not memory:
        raise AssertionError("No memory samples")
    print(f"Memory {memory[0]:.1f} → {memory[-1]:.1f} MiB, peak {max(memory):.1f} MiB")
    if offsets:
        print(f"Decoded offset range {min(offsets):.1f}–{max(offsets):.1f} ms")
    if failures:
        raise AssertionError(f"{failures} interruptions or sync failures")
    return "OK"
