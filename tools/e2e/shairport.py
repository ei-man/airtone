"""Isolated AirPlay 1 and DLNA receivers and checks on their decoded stereo output."""

import subprocess
import tempfile
import time
import uuid
from contextlib import contextmanager, ExitStack
from pathlib import Path

import numpy as np

IMAGE = "mikebrady/shairport-sync@sha256:8caaba5438236f9e6d3e4c3d87c638cfa8867794d51f86ad70ef90b0fc140751"
START = """
dbus-uuidgen --ensure
dbus-daemon --system
avahi-daemon --daemonize --no-chroot >&2
# Match the 250 ms playout latency this receiver advertises at RECORD.
echo 'general = { audio_backend_buffer_desired_length_in_seconds = 0.25; };' > /tmp/output.conf
exec shairport-sync -c /tmp/output.conf -a "$1" -o stdout
"""
RATE = 44100
SECOND = RATE * 4  # 16-bit stereo


def docker(*args):
    subprocess.run(["docker", *args], check=True, timeout=60, stdout=subprocess.DEVNULL)


@contextmanager
def speakers(network, mode):
    with ExitStack() as stack:
        directory = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        pair = []
        for letter in "AB":
            name = f"AirTone {letter} {uuid.uuid4().hex[:6]}"
            container = name.replace(" ", "-").lower()
            path = directory / letter
            output = stack.enter_context(path.open("wb"))
            if mode == "dlna" or (mode == "mixed" and letter == "B"):
                script = Path(__file__).resolve().with_name("renderer.py")
                command = ["-v", f"{script}:/renderer.py:ro",
                           "python@sha256:9ef1a599f863231c3d91e941389bfdc4a2d6070557243d54df1a4e57015b960e",
                           "python", "-u", "/renderer.py", name]
            else:
                command = ["--entrypoint", "sh", IMAGE, "-ec", START, "speaker", name]
            process = subprocess.Popen([
                "docker", "run", "--rm", "--name", container, "--network", network,
                *command,
            ], stdout=output)
            stack.callback(process.wait, timeout=10)
            stack.callback(subprocess.run, ["docker", "stop", "-t", "1", container],
                           stdout=subprocess.DEVNULL, timeout=15)
            pair.append(Speaker(name, container, path))
        yield pair


class Speaker:
    def __init__(self, name, container, path):
        self.name = name
        self.container = container
        self.path = path

    def size(self):
        return self.path.stat().st_size

    def samples(self, end):
        stereo = np.fromfile(self.path, "<i2", count=RATE * 2, offset=end - SECOND)
        left = stereo[::2].astype(float)
        return left - left.mean()


def sweep_level(audio, expected):
    # Both music apps sweep 800 Hz in four seconds, in distinct bands.
    blocks = audio.reshape(10, -1)
    spectrum = abs(np.fft.rfft(blocks * np.hanning(blocks.shape[1])))
    peak = spectrum.max(axis=1)
    for name, start in (("low", 400), ("high", 1800)):
        band = spectrum[:, start // 10 - 1:start // 10 + 82]
        strength = band.max(axis=1)
        if expected not in (name, "bothSources"):
            if np.any(strength > peak * 0.1):
                raise AssertionError(f"Unselected {name} source is audible")
            continue
        steps = np.diff(band.argmax(axis=1)) % 80
        if not np.all(strength > peak * 0.3) or np.count_nonzero(abs(steps - 2) <= 1) < 8:
            raise AssertionError(f"Missing {name} sweep")
    return float(audio.std())


def click_level(audio):
    # Two short clicks half a second apart, with silence in between.
    active = np.abs(audio) > np.abs(audio).max() * .25
    half = RATE // 2
    if not 200 < active.sum() < 1300 or np.count_nonzero(active[:half] & active[half:]) < 80:
        raise AssertionError("Missing calibration clicks")
    return float(audio.std())


class Listener:
    def __init__(self, pair):
        self.pair = pair
        self.levels = None

    def __call__(self, request):
        if request in ("pause", "resume"):
            docker("pause" if request == "pause" else "unpause", self.pair[0].container)
            return "OK"

        # Wait for an entire fresh second after a change. An idle receiver
        # must stop producing bytes for that same interval.
        start = time.monotonic()
        initial = ends = [s.size() for s in self.pair]
        last_write = [start, start]
        expected = request if request in ("high", "bothSources") else "low"
        active = {"silent": (), "first": (0,), "second": (1,), "louder": (0,),
                  "low": (0,), "high": (0,), "bothSources": (0,)}.get(request, (0, 1))
        while True:
            time.sleep(.1)
            now = time.monotonic()
            previous = ends
            ends = [s.size() for s in self.pair]
            try:
                levels = [0., 0.]
                for i, speaker in enumerate(self.pair):
                    if previous[i] != ends[i]:
                        last_write[i] = now
                    if i in active:
                        if ends[i] - initial[i] < SECOND or now - last_write[i] > .2:
                            raise AssertionError(f"{speaker.name} has no fresh audio")
                        pcm = speaker.samples(ends[i])
                        levels[i] = click_level(pcm) if request == "clicks" else sweep_level(pcm, expected)
                    elif now - last_write[i] < 1:
                        raise AssertionError(f"{speaker.name} still playing")
                self.check_volume(request, levels)
                break
            except AssertionError:
                if now - start > 10:
                    raise
        if request == "sync":
            print("Median decoded offset", check_sync(self.pair), "ms")
        self.levels = levels
        return "OK " + " ".join(f"{level:.1f}" for level in levels)

    def check_volume(self, request, levels):
        if request in ("individual", "louder") and levels[0] < self.levels[0] * 1.15:
            raise AssertionError("First speaker did not get louder")
        if request == "individual" and abs(levels[1] / self.levels[1] - 1) > .15:
            raise AssertionError("Second speaker changed volume")
        if request == "group" and any(v >= .8 * old for v, old in zip(levels, self.levels)):
            raise AssertionError("Both speakers should get quieter")


def check_sync(pair):
    # stdout is delivered in bursts. Sample several times so one late pipe
    # read does not look like a consistently late speaker.
    delays = []
    for _ in range(7):
        ends = [s.size() for s in pair]
        a, b = [s.samples(end) for s, end in zip(pair, ends)]
        correlation = np.fft.irfft(np.fft.rfft(a) * np.fft.rfft(b).conj())
        if correlation.max() < 0.6 * RATE * a.std() * b.std() or correlation.max() <= 0:
            raise AssertionError("Speakers are playing different audio")
        lag = correlation.argmax()
        delays.append(round(1000 * int(min(lag, RATE - lag)) / RATE, 1))
        time.sleep(0.09)
    median = float(np.median(delays))
    if median > 20:
        raise AssertionError(f"Speakers out of sync (ms): {delays}")
    return median
