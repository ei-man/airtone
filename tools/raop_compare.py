#!/usr/bin/env python3
"""Compares the JSON summaries left behind by two or more raop_probe.py runs.

When one sender drives several sinks at once there is really only one question:
were they handed the same RTP timestamp for the same audio? Every sink is
carrying the same captured audio, so a shared group clock means that at any
given instant each sink has been sent the same timestamp for it. If they
disagree, then whatever the sender believes it is doing, the speakers have been
told to play the same audio at different times.

Sequence numbers cannot answer that. They are per-session counters whose origins
are unrelated, so two sinks agreeing on a sequence number would mean nothing and
disagreeing would mean nothing either. Only the RTP timestamp says *which
audio* a packet carries.

How this is measured, and how it used to be measured
----------------------------------------------------
This script used to fit a least-squares line -- rate and intercept -- through
each sink's SYNC anchors and evaluate the two fits at shared instants. Do not
put that back. It reports drift that does not exist: two independently noisy
fits diverge, and on a capture whose sinks had received byte-identical RTP
timestamps it announced clock rates of 44278.5 and 44584.8 Hz against a nominal
44100 -- both wrong by 0.4% in different directions -- and called two identical
timelines 64.8 ms apart. A false failure is worse than no tool at all.

The honest measurement needs no clock model whatsoever. All sinks in a group are
fed by one emit loop: `AudioStreamer.emitPacket` takes one group timestamp and
hands that same integer to every sink in the array before it moves on. So the
question is answerable directly. Each probe samples its audio stream once a
second -- on a grid taken from the host's monotonic clock, so every instance
samples the *same emitted packet* -- and this script pairs those samples across
sinks by nearest receive time and subtracts the two RTP timestamps. Identical
means identical. There is nothing to fit and no rate to estimate.

Contiguity is checked per stream as well, because a gap is its own bug and is
precisely what the group clock exists to prevent: for a stream that never
skipped, the span from first to last RTP timestamp is exactly 352 frames times
one less than the number of packets that arrived.

SYNC packets are read only for the latency each sink was given. That is the gap
between the now-playing timestamp at offset 4 and the next-packet timestamp at
offset 16, it is a property of the receiver rather than of the audio, and two
sinks are perfectly entitled to differ on it. It is printed, never compared.

Run it over the files the probes wrote:
    python3 raop_compare.py raop_probe_0.json raop_probe_1.json [...]

Differences are reported in frames and in milliseconds at the stream's sample
rate. Zero everywhere is what a working group clock looks like; anything else is
the amount by which the sinks were not given the same audio at the same time.

One artefact worth recognising before believing a small failure: if a sampling
instant falls in the microseconds between one sink receiving a packet and
another receiving the same one, the two probes sample adjacent packets, and that
single pair differs by exactly one packet with a matching gap in receive time.
Every pair is printed with its receive-time gap so that case is visible rather
than mysterious.
"""
import bisect
import json
import sys

# Frames in one RAOP audio packet. Used to state a difference in packets as well
# as frames, and to check that a stream advanced by exactly one packet per
# packet.
FRAMES_PER_PACKET = 352

# How far apart two samples may sit in receive time and still be taken for the
# same emitted packet. All sinks receive one emitted packet within microseconds
# of each other, and samples within a sink are a second apart, so anything in
# between separates a real pairing from no pairing at all. 50 ms is generous
# against process scheduling on a busy host while staying far below the one
# second that would let a sample pair with its neighbour.
MATCH_TOLERANCE_S = 0.050


def s32(delta):
    """The signed 32-bit reading of a difference between RTP timestamps.

    RTP timestamps wrap at 2**32 and a session can sit across the wrap, so the
    subtraction has to happen in 32 bits and be given a sign afterwards.
    Widening to Python's unbounded integers first and subtracting there turns a
    one-frame step across the wrap into a four-billion-frame jump, which is the
    single easiest way to get a confidently wrong answer out of this script.
    """
    return ((delta + 0x80000000) & 0xFFFFFFFF) - 0x80000000


def millis(frames, rate):
    return frames / rate * 1000.0


class Stream:
    """One sink's run: what audio reached it, and when.

    Receive times are lifted onto the host's monotonic clock by adding back the
    probe's own start, since each probe records `at` relative to itself. Both
    probes run on the machine the firewall range belongs to, where
    CLOCK_MONOTONIC has one system-wide origin, so this puts every instance on a
    single axis. A summary written before that field existed is treated as
    starting at zero -- it has no audio samples either, so it can only be
    described, not compared.
    """

    def __init__(self, path, summary):
        self.path = path
        self.summary = summary
        self.label = summary.get("label") or summary.get("mdns_name") or path
        self.rate = float(summary.get("sample_rate") or 44100)
        self.packets = summary.get("audio_packets") or 0
        self.first = summary.get("first")
        self.last = summary.get("last")

        origin = float(summary.get("monotonic_start") or 0.0)
        self.samples = sorted(
            (origin + float(s["at"]), int(s["sequence"]), int(s["rtp_timestamp"]))
            for s in summary.get("audio_samples") or []
        )
        self.times = [t for t, _, _ in self.samples]

        # What the sender thinks this sink's buffer depth is, from the first
        # SYNC. Reported rather than compared: it is allowed to differ per sink.
        syncs = summary.get("syncs") or []
        self.sync_count = len(syncs)
        self.latency = s32(syncs[0]["next_rtp"] - syncs[0]["now_rtp"]) if syncs else None

    @property
    def usable(self):
        return bool(self.samples)

    def contiguity(self):
        """(span, expected, sequence steps) in frames, or None without audio."""
        if not (self.first and self.last and self.packets):
            return None
        span = s32(self.last["rtp_timestamp"] - self.first["rtp_timestamp"])
        expected = (self.packets - 1) * FRAMES_PER_PACKET
        steps = (self.last["sequence"] - self.first["sequence"]) & 0xFFFF
        return span, expected, steps


def describe(stream):
    """Prints one sink's run. Returns True if the stream was contiguous."""
    ssrc = stream.summary.get("ssrc")
    print("%s  %s  ssrc %s  %d audio packets  %d samples  %d syncs"
          % (stream.path, stream.label,
             "0x%08x" % ssrc if ssrc is not None else "none",
             stream.packets, len(stream.samples), stream.sync_count))

    contiguity = stream.contiguity()
    if contiguity is None:
        print("  no audio packets arrived at all -- this sink was never fed")
        print()
        return True

    span, expected, steps = contiguity
    print("  first (seq %d, rtp %u)  last (seq %d, rtp %u)"
          % (stream.first["sequence"], stream.first["rtp_timestamp"],
             stream.last["sequence"], stream.last["rtp_timestamp"]))
    contiguous = span == expected and steps == stream.packets - 1
    if contiguous:
        print("  contiguous: %d frames over %d packets, exactly %d frames each"
              % (span, stream.packets, FRAMES_PER_PACKET))
    else:
        missing = span - expected
        print("  GAP: %d frames span but only %d packets arrived -- %+d frames "
              "(%+.1f packets) unaccounted for, and %d sequence steps"
              % (span, stream.packets, missing,
                 missing / float(FRAMES_PER_PACKET), steps))

    if stream.latency is not None:
        print("  sender is using %d frames (%.0f ms) of latency for this sink"
              % (stream.latency, millis(stream.latency, stream.rate)))
    else:
        print("  no SYNC packets -- the sender never stated a latency for this sink")
    print()
    return contiguous


def pair_samples(a, b):
    """Pairs a's samples with b's by nearest receive time.

    Returns (pairs, unmatched), where each pair is
    (receive time, gap in receive time, RTP difference a - b).
    """
    pairs = []
    unmatched = 0
    for t, _, rtp in a.samples:
        i = bisect.bisect_left(b.times, t)
        best = None
        for j in (i - 1, i):
            if 0 <= j < len(b.times):
                gap = abs(b.times[j] - t)
                if best is None or gap < best[0]:
                    best = (gap, j)
        if best is None or best[0] > MATCH_TOLERANCE_S:
            # No counterpart: normal for the stretch before a later sink joined,
            # or after an earlier one was torn down.
            unmatched += 1
            continue
        gap, j = best
        pairs.append((t, gap, s32(rtp - b.samples[j][2])))
    return pairs, unmatched


def compare(a, b):
    """Prints one pair's verdict. Returns the worst difference, or None."""
    print("%s vs %s" % (a.label, b.label))
    if not (a.usable and b.usable):
        which = [s.label for s in (a, b) if not s.usable]
        print("  cannot compare: no audio samples from %s, so there is no "
              "instant at which both sinks can be read" % " or ".join(which))
        print()
        return None

    if a.first and b.first:
        join = s32(b.first["rtp_timestamp"] - a.first["rtp_timestamp"])
        if join:
            later = b.label if join > 0 else a.label
            print("  %s started %d frames (%.1f packets, %.1f s) into the "
                  "stream the other was already receiving"
                  % (later, abs(join), abs(join) / float(FRAMES_PER_PACKET),
                     abs(join) / a.rate))
        else:
            print("  both sinks started on the same RTP timestamp")
    if a.last and b.last and a.last["rtp_timestamp"] == b.last["rtp_timestamp"]:
        print("  both streams end on rtp %u" % a.last["rtp_timestamp"])

    pairs, unmatched = pair_samples(a, b)
    if not pairs:
        print("  cannot compare: no sample of %s lands within %.0f ms of one "
              "from %s, so the runs never overlapped"
              % (a.label, MATCH_TOLERANCE_S * 1000.0, b.label))
        print()
        return None

    diffs = [d for _, _, d in pairs]
    worst = max(diffs, key=abs)
    widest = max(gap for _, gap, _ in pairs)
    print("  %d of %d samples matched by receive time (%d had no counterpart), "
          "matched to within %.3f ms"
          % (len(pairs), len(a.samples), unmatched, widest * 1000.0))

    if worst == 0:
        print("    RTP difference at every matched sample: 0 frames")
        print("  IN SYNC: both sinks were handed the same RTP timestamp for the "
              "same audio.")
    else:
        disagreeing = [(t, gap, d) for t, gap, d in pairs if d]
        low, high = min(diffs), max(diffs)
        print("    RTP difference across matched samples: %+d to %+d frames "
              "(%+.3f to %+.3f ms), nonzero at %d of %d"
              % (low, high, millis(low, a.rate), millis(high, a.rate),
                 len(disagreeing), len(pairs)))
        for t, gap, d in disagreeing[:5]:
            print("    at %+9.3f s  %+8d frames (%+8.3f ms)  receive times "
                  "%.3f ms apart" % (t - pairs[0][0], d, millis(d, a.rate),
                                     gap * 1000.0))
        if len(disagreeing) > 5:
            print("    ... and %d more" % (len(disagreeing) - 5))
        ahead = a.label if worst > 0 else b.label
        behind = b.label if worst > 0 else a.label
        scale = ("under one packet" if abs(worst) < FRAMES_PER_PACKET
                 else "%.1f packets" % (abs(worst) / float(FRAMES_PER_PACKET)))
        print("  NOT IN SYNC: %s was handed timestamps up to %d frames (%.3f ms, "
              "%s) ahead of %s for the same audio."
              % (ahead, abs(worst), abs(millis(worst, a.rate)), scale, behind))
    print()
    return worst


def main(argv):
    if len(argv) < 2:
        print(__doc__.strip(), file=sys.stderr)
        return 2

    streams = []
    for path in argv:
        try:
            with open(path) as handle:
                streams.append(Stream(path, json.load(handle)))
        except OSError as exc:
            print("cannot read %s: %s" % (path, exc), file=sys.stderr)
            return 1
        except (KeyError, TypeError, ValueError) as exc:
            print("%s is not a raop_probe summary: %s" % (path, exc), file=sys.stderr)
            return 1

    gapped = [s.label for s in streams if not describe(s)]

    results = []
    for i in range(len(streams)):
        for j in range(i + 1, len(streams)):
            results.append(compare(streams[i], streams[j]))

    measured = [abs(r) for r in results if r is not None]
    if not measured:
        print("VERDICT: nothing could be compared -- no pair of runs overlapped "
              "with audio samples on both sides.")
        return 1
    if len(measured) < len(results):
        print("VERDICT: incomplete -- %d of %d pairs could not be compared."
              % (len(results) - len(measured), len(results)))
        return 1

    worst = max(measured)
    if worst:
        print("VERDICT: the instances do not agree. Worst pair differs by %d "
              "frames (%.3f ms)." % (worst, millis(worst, streams[0].rate)))
        return 1
    if gapped:
        # The timelines agree, which is the headline question, but a stream that
        # skipped is still a fault and must not exit 0.
        print("VERDICT: all %d instances share one RTP timeline, but %s dropped "
              "audio mid-stream." % (len(streams), " and ".join(gapped)))
        return 1
    print("VERDICT: all %d instances share one RTP timeline." % len(streams))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
