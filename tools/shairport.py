"""Two independent AirPlay 1 receivers and checks on their decoded stereo output."""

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
exec shairport-sync -a "$1" -o stdout
"""
RATE = 44100
SECOND = RATE * 4  # 16-bit stereo


def docker(*args):
    subprocess.run(["docker", *args], check=True, timeout=60, stdout=subprocess.DEVNULL)


@contextmanager
def speakers(network):
    with ExitStack() as stack:
        directory = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        pair = []
        for letter in "AB":
            name = f"AirTone {letter} {uuid.uuid4().hex[:6]}"
            container = name.replace(" ", "-").lower()
            path = directory / letter
            output = stack.enter_context(path.open("wb"))
            process = subprocess.Popen([
                "docker", "run", "--rm", "--name", container, "--network", network,
                "--entrypoint", "sh", IMAGE, "-ec", START, "speaker", name,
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

    @contextmanager
    def offline(self):
        docker("pause", self.container)
        try:
            yield
        finally:
            docker("unpause", self.container)

    def size(self):
        return self.path.stat().st_size

    def samples(self, end):
        stereo = np.fromfile(self.path, "<i2", count=RATE * 2, offset=end - SECOND)
        left = stereo[::2].astype(float)
        return left - left.mean()


def sweep_level(audio):
    # TestMusic sweeps 400–1200 Hz at 200 Hz/s. Check pitch over time, including
    # loops, so silence, arbitrary noise or a stuck note cannot pass.
    blocks = audio.reshape(10, -1)
    spectrum = abs(np.fft.rfft(blocks * np.hanning(blocks.shape[1])))
    pitch = spectrum.argmax(axis=1) * 10
    steps = np.diff(pitch) % 800
    if not (np.all((390 <= pitch) & (pitch <= 1210)) and
            np.count_nonzero(abs(steps - 20) <= 10) >= 8):
        raise AssertionError(f"Expected test music, heard peaks at {pitch} Hz")
    return float(audio.std())


def listen(pair, active):
    # Read both ends on the same host clock. Only accept newly decoded audio.
    starts = [s.size() for s in pair]
    time.sleep(1.2)
    ends = [s.size() for s in pair]
    levels = {}
    for speaker, start, end in zip(pair, starts, ends):
        if speaker in active:
            if end - start < SECOND:
                raise AssertionError(f"{speaker.name} stopped playing")
            levels[speaker] = sweep_level(speaker.samples(end))
        elif end != start:
            raise AssertionError(f"{speaker.name} is still playing")
    if len(active) == 2:
        check_sync(pair)
    print("Decoded levels", [round(levels.get(s, 0), 2) for s in pair])
    return levels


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
        delays.append(round(1000 * min(lag, RATE - lag) / RATE, 1))
        time.sleep(0.09)
    print("Median decoded offset", np.median(delays), "ms")
    if np.median(delays) > 20:
        raise AssertionError(f"Speakers out of sync (ms): {delays}")
