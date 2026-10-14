#!/usr/bin/env python3
"""A fake RAOP receiver that deliberately provokes retransmissions.

Real hardware only asks for a resend when the network actually loses a packet,
which cannot be arranged on demand. This sink completes the handshake, watches
the audio stream, and then asks for packets back: one it knows the sender still
holds, and one far enough in the past that the ring must have evicted it. It
then checks what comes back on the control channel.

Run with the host address as the first argument:
    python3 raop_probe.py <this-host-ip> [seconds] [silent-after]

`silent-after` reproduces the other fault this sink exists for: a receiver that
keeps taking audio while its control channel dies. Given a number of seconds, it
answers the handshake normally and then, that long after RECORD, stops replying
to RTSP entirely — never closing the socket, never sending a clock query, still
reading every audio packet. That is precisely what a Denon AVR on Wi-Fi
did, ten seconds into every session, and it is the case the sender must ride out
instead of tearing down a stream that was playing.

Not simulated by unplugging anything: the point is that TCP stays up and the
audio keeps arriving, so nothing below the application layer reports a fault.

Several sinks at once:
    python3 raop_probe.py <this-host-ip> 90 --instance 0
    python3 raop_probe.py <this-host-ip> 90 --instance 1

`--instance N` offsets every port and gives the sink its own mDNS service name
and host alias, so two or more probes can advertise side by side and a sender
can be pointed at all of them at once. Instance 0 is exactly what this script
has always been — 1750/1752/1754/1756, advertised as `AirToneProbe` — so
anything that ran before keeps running unchanged; instance 1 is
1751/1753/1755/1757 as `AirToneProbe2`, and so on.

Every run writes `raop_probe_<instance>.json` when it exits: the name it
advertised, the SSRC, the first and last (sequence, RTP timestamp) it saw, how
many audio packets arrived, a once-a-second sample of the audio stream, and
every SYNC the sender sent. `raop_compare.py` reads two or more of those and
answers the only question a multi-sink session really poses — whether the sinks
were handed the same RTP timeline. Every sink carries the same captured audio,
so nothing else demonstrates a shared clock.
"""
import argparse
import ctypes
import json
import signal
import socket
import struct
import subprocess
import sys
import threading
import time

parser = argparse.ArgumentParser(
    description="A fake RAOP receiver that deliberately provokes retransmissions.")
parser.add_argument("host", help="address to advertise and bind on")
parser.add_argument("seconds", nargs="?", type=int, default=90,
                    help="how long to run (default 90)")
parser.add_argument("silent_after", nargs="?", type=float, default=None,
                    help="stop answering RTSP this long after RECORD")
parser.add_argument("--instance", type=int, default=0,
                    help="which sink this is; offsets every port and the mDNS "
                         "name so several can run at once (default 0)")
args = parser.parse_args()

HOST = args.host
DURATION = args.seconds
SILENT_AFTER = args.silent_after
INSTANCE = args.instance

# Instance 0 keeps the original identity, so an existing invocation advertises
# and resolves exactly as it did. Later instances need a distinct MAC as well
# as a distinct label: the MAC half of a RAOP service name is what senders key
# a receiver on, and two sinks sharing one would be treated as one device that
# kept changing address.
LABEL = "AirToneProbe" if INSTANCE == 0 else "AirToneProbe%d" % (INSTANCE + 1)
ALIAS = "%s.local" % LABEL.lower()
MAC = "0011223344%02X" % (0x66 + INSTANCE)
SERVICE_NAME = "%s@%s" % (MAC, LABEL)
SAMPLE_RATE = 44100

# How often the audio stream is sampled into the summary, in seconds. At 352
# frames a packet that is one sample per ~125 packets.
#
# The grid is deliberately laid on the *host's* monotonic clock -- floor(now /
# interval) -- and not on a count of this sink's own packets. Every instance
# runs on this one machine, where CLOCK_MONOTONIC has a single system-wide
# origin, so a shared grid makes all instances sample the same emitted packet.
# Counting packets per sink would not: a sink that joined mid-session starts its
# count at whatever packet it first saw, so two sinks would land up to half an
# interval -- around sixty packets -- apart, and raop_compare.py, which pairs
# samples by receive time, would read that sampling phase as twenty thousand
# frames of disagreement between two perfectly synchronised sinks.
AUDIO_SAMPLE_INTERVAL = 1.0

# Fixed ports inside 1714-1764 (the KDE Connect range, which desktop firewalls
# commonly allow; open it if yours does not). Ephemeral ports are silently
# dropped by a default-deny firewall and the sender
# never notices -- UDP is fire and forget, so the session looks perfectly
# healthy while no audio arrives at all.
#
# That range is also why --instance cannot simply add a thousand to everything:
# it is 51 ports and there is nothing outside it. Instances are packed inside it
# instead. Each takes an eight-port window and keeps the historic stride of two
# within it -- lane 0 gets w, w+2, w+4, w+6 and lane 1 the odd ports in between,
# so two instances fill one window exactly and no UDP port is ever claimed
# twice. The window walks *down* from 1750 rather than up, because 1750+8 would
# put instance 2's timing port past 1764 and back into the silent-drop failure
# this comment exists to prevent. Instance 0 therefore lands on the original
# ports, instance 9 is the last one that fits, and instance 10 is refused
# outright rather than binding a port the firewall eats.
ALLOWED_PORTS = range(1714, 1765)  # 1714:1764/udp and /tcp must be open inbound


def ports_for(instance):
    """RTSP, audio, control and timing ports for one instance."""
    window = 1750 - 8 * (instance // 2)
    lane = instance % 2
    return tuple(window + lane + 2 * step for step in range(4))


RTSP_PORT, AUDIO_BIND, CONTROL_BIND, TIMING_BIND = ports_for(INSTANCE)
for _port in (RTSP_PORT, AUDIO_BIND, CONTROL_BIND, TIMING_BIND):
    if _port not in ALLOWED_PORTS:
        sys.exit("instance %d wants port %d, outside the %d-%d range the firewall allows; "
                 "audio on a blocked port is dropped without any error, so this "
                 "is refused rather than run" %
                 (INSTANCE, _port, ALLOWED_PORTS[0], ALLOWED_PORTS[-1]))

# A second sink labels its output; instance 0 prints exactly what it always did.
# Two probes writing to one terminal are unreadable otherwise.
PREFIX = "" if INSTANCE == 0 else "[%d] " % INSTANCE

state = {
    "seqs": [],          # audio sequence numbers seen, in arrival order
    "stamps": [],        # RTP timestamps, parallel to "seqs"
    "ssrc": None,        # the stream identity, taken from the first packet
    "syncs": [],         # what the sender said its clock was doing
    "resent": {},        # seq -> wrapped packet bytes
    "audio_samples": [], # (at, sequence, rtp) once a second, for raop_compare
    "sample_slot": None, # which AUDIO_SAMPLE_INTERVAL slot was last sampled
    "audio_packets": 0,
    "control_port": None,
    "log": [],
    "record_at": None,
}


def note(message):
    line = "%8.3f %s%s" % (time.monotonic() - START, PREFIX, message)
    print(line, flush=True)
    state["log"].append(line)


START = time.monotonic()


def udp(port=0):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.bind(("0.0.0.0", port))
    return s


audio_sock = udp(AUDIO_BIND)
control_sock = udp(CONTROL_BIND)
timing_sock = udp(TIMING_BIND)
AUDIO_PORT = audio_sock.getsockname()[1]
CONTROL_PORT = control_sock.getsockname()[1]
TIMING_PORT = timing_sock.getsockname()[1]


def audio_loop():
    while True:
        try:
            data, _ = audio_sock.recvfrom(4096)
        except OSError:
            return
        if len(data) < 12:
            continue
        # The 12-byte audio header, big-endian, per RaopPackets.writeAudioHeader:
        # sequence at offset 2, the 32-bit RTP timestamp at 4, the SSRC at 8.
        # The timestamp is the one that says *which audio* this packet carries;
        # the sequence only says what order it was sent in, and its origin is
        # arbitrary per session. Comparing two sinks needs the timestamp.
        seq = struct.unpack(">H", data[2:4])[0]
        timestamp, ssrc = struct.unpack(">II", data[4:12])
        now = time.monotonic()
        state["seqs"].append(seq)
        state["stamps"].append(timestamp)
        if state["ssrc"] is None:
            state["ssrc"] = ssrc
            note("audio stream ssrc 0x%08x" % ssrc)
        state["audio_packets"] += 1
        # First packet of each interval slot; see AUDIO_SAMPLE_INTERVAL for why
        # the slot comes from the host clock rather than from a packet count.
        slot = int(now // AUDIO_SAMPLE_INTERVAL)
        if slot != state["sample_slot"]:
            state["sample_slot"] = slot
            state["audio_samples"].append({
                "at": round(now - START, 6),
                "sequence": seq,
                "rtp_timestamp": timestamp,
            })


def control_loop():
    while True:
        try:
            data, addr = control_sock.recvfrom(4096)
        except OSError:
            return
        kind = data[1] & 0x7F
        if kind == 0x56:
            # A retransmission: four bytes of wrapper, then the original packet.
            inner = data[4:]
            seq = struct.unpack(">H", inner[2:4])[0]
            state["resent"][seq] = inner
            note("<-- resend response for seq %d, %d bytes wrapped" % (seq, len(inner)))
        elif kind == 0x54:
            # sync, once a second -- recorded rather than ignored, because it is
            # the only packet that ties the sender's RTP clock to a wall clock.
            # Layout per RaopPackets.sync(): the RTP time that should be playing
            # now at offset 4 (that is timestamp minus the latency we claimed at
            # RECORD), the 64-bit NTP instant it should be playing at at offset
            # 8, and the RTP time of the next audio packet at offset 16.
            if len(data) >= 20:
                now_rtp, ntp, next_rtp = struct.unpack(">IQI", data[4:20])
                state["syncs"].append({
                    "at": round(time.monotonic() - START, 6),
                    "is_first": bool(data[0] & 0x10),
                    "now_rtp": now_rtp,
                    "next_rtp": next_rtp,
                    "ntp": ntp,
                    # 32.32 fixed point, and the seconds are already seconds
                    # since the *Unix* epoch: NtpTime's KDoc records that the
                    # 1900 offset is deliberately omitted, because that is what
                    # real RAOP senders put on the wire. Subtracting the usual
                    # 2208988800 here does not correct anything, it invents a
                    # 1956 timestamp out of a correct one -- which is exactly
                    # what this line used to do. Do not "fix" it back.
                    "ntp_unix": round((ntp >> 32)
                                      + (ntp & 0xFFFFFFFF) / 2.0 ** 32, 6),
                })
        else:
            note("<-- control type 0x%02x" % kind)


def timing_loop():
    while True:
        try:
            data, addr = timing_sock.recvfrom(4096)
        except OSError:
            return
        # Ask the sender what time it is, so it looks like a real receiver.
        del data, addr


threading.Thread(target=audio_loop, daemon=True).start()
threading.Thread(target=control_loop, daemon=True).start()
threading.Thread(target=timing_loop, daemon=True).start()

# A publisher that outlives this process advertises a receiver with nothing
# listening behind it, for as long as the machine stays up. The `finally` below
# cannot be relied on -- a SIGKILL or a closed terminal never runs it -- so the
# kernel is asked to do it instead. libc is resolved before the fork because
# preexec_fn runs in a threaded child, where only the bare syscall is safe.
_libc = ctypes.CDLL("libc.so.6", use_errno=True)


def _die_with_parent():
    _libc.prctl(1, signal.SIGTERM)  # PR_SET_PDEATHSIG


# Advertise. An explicit address record is required or avahi publishes the
# docker bridge IPs, which the phone cannot reach.
publishers = [
    subprocess.Popen(["avahi-publish", "-a", "-R", ALIAS, HOST],
                     preexec_fn=_die_with_parent),
    subprocess.Popen([
        "avahi-publish", "-s", "-H", ALIAS,
        SERVICE_NAME, "_raop._tcp", str(RTSP_PORT),
        "txtvers=1", "ch=2", "cn=0,1", "et=0", "sr=44100", "ss=16", "pw=false",
        "vn=65537", "tp=UDP", "vs=130.14", "am=AirPort4,107", "md=0,1,2", "sf=0x4",
    ], preexec_fn=_die_with_parent),
]
note("advertising %s on %s:%d (audio %d, control %d, timing %d)"
     % (LABEL, HOST, RTSP_PORT, AUDIO_PORT, CONTROL_PORT, TIMING_PORT))

server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
server.bind(("0.0.0.0", RTSP_PORT))
server.listen(1)
server.settimeout(DURATION)


def probe(sender_ip):
    """Asks for packets back once the stream is running."""
    time.sleep(6)
    seen = list(state["seqs"])
    if not seen:
        note("PROBE: no audio arrived, nothing to ask for")
        return

    recent = seen[-20]
    note("PROBE: asking for seq %d (recent, must be in the ring)" % recent)
    request = struct.pack(">BBHHH", 0x80, 0xD5, 1, recent, 1)
    control_sock.sendto(request, (sender_ip, state["control_port"]))

    time.sleep(2)
    ok = recent in state["resent"]
    note("RESULT recent seq %d resent: %s" % (recent, "YES" if ok else "NO"))
    if ok:
        note("RESULT payload %d bytes, seq matches request" % len(state["resent"][recent]))

    # Three packets at once, to check the count field is honoured. Re-read the
    # arrival list first: two seconds have passed since the snapshot above, and
    # at a two-second buffer depth that is the whole ring.
    seen = list(state["seqs"])
    burst = seen[-10]
    note("PROBE: asking for seq %d x3" % burst)
    control_sock.sendto(struct.pack(">BBHHH", 0x80, 0xD5, 1, burst, 3),
                        (sender_ip, state["control_port"]))
    time.sleep(2)
    got = [s for s in (burst, burst + 1, burst + 2) if s in state["resent"]]
    note("RESULT burst: got %d of 3 back (%s)" % (len(got), got))

    # Something long evicted: the ring is sized from the buffer depth.
    ancient = (seen[0] - 5000) & 0xFFFF
    note("PROBE: asking for seq %d (ancient, must be refused silently)" % ancient)
    before = len(state["resent"])
    control_sock.sendto(struct.pack(">BBHHH", 0x80, 0xD5, 1, ancient, 1),
                        (sender_ip, state["control_port"]))
    time.sleep(2)
    note("RESULT ancient: %s" % ("no reply, correct" if len(state["resent"]) == before
                                 else "SOMETHING CAME BACK, WRONG"))


def gone_quiet(started_at):
    """True once this connection's control channel is meant to have died.

    Per connection, not global: a sender that reconnects must get a working
    handshake and then be let down again the same way, which is what the real
    receiver did. Wedging the reconnect too would only test the connect path.
    """
    if SILENT_AFTER is None or started_at[0] is None:
        return False
    return time.monotonic() - started_at[0] >= SILENT_AFTER


def handle(conn, sender_ip):
    conn.settimeout(DURATION)
    # One-element list so the request loop below can assign into it.
    started_at = [None]
    buffered = b""
    while True:
        try:
            chunk = conn.recv(65536)
        except OSError:
            return
        if not chunk:
            return
        buffered += chunk
        while b"\r\n\r\n" in buffered:
            head, rest = buffered.split(b"\r\n\r\n", 1)
            lines = head.decode("utf-8", "replace").split("\r\n")
            headers = {}
            for line in lines[1:]:
                if ":" in line:
                    k, v = line.split(":", 1)
                    headers[k.strip().lower()] = v.strip()
            length = int(headers.get("content-length", 0))
            if len(rest) < length:
                break
            body = rest[:length]
            buffered = rest[length:]

            method = lines[0].split(" ")[0]
            cseq = headers.get("cseq", "0")
            note("--> %s" % lines[0])

            if gone_quiet(started_at):
                # Read it, act on nothing, answer nothing. The socket stays
                # open, so the sender sees a read timeout rather than a reset
                # and has no way to tell this from a wedged receiver.
                note("    (silent: no reply to CSeq %s)" % cseq)
                del body
                continue

            extra = ""
            payload = b""
            if method == "SETUP":
                transport = headers.get("transport", "")
                for part in transport.split(";"):
                    if part.startswith("control_port="):
                        state["control_port"] = int(part.split("=")[1])
                note("sender control port is %s" % state["control_port"])
                extra = ("Transport: RTP/AVP/UDP;unicast;mode=record;"
                         "server_port=%d;control_port=%d;timing_port=%d\r\n"
                         "Session: 1\r\nAudio-Jack-Status: connected\r\n"
                         % (AUDIO_PORT, CONTROL_PORT, TIMING_PORT))
            elif method == "RECORD":
                # Deliberately reports a latency, unlike the real hardware.
                extra = "Audio-Latency: 88200\r\n"
                started_at[0] = time.monotonic()
                if state["record_at"] is None:
                    state["record_at"] = started_at[0]
                threading.Thread(target=probe, args=(sender_ip,), daemon=True).start()
            elif method == "GET_PARAMETER":
                payload = b"volume: -15.000000\r\n"
                extra = "Content-Type: text/parameters\r\nContent-Length: %d\r\n" % len(payload)
            elif method == "POST":
                payload = b"\x00" * 712
                extra = ("Content-Type: application/octet-stream\r\n"
                         "Content-Length: %d\r\n" % len(payload))
            elif method == "OPTIONS":
                extra = ("Public: ANNOUNCE, SETUP, RECORD, PAUSE, FLUSH, TEARDOWN, "
                         "OPTIONS, POST, GET_PARAMETER, SET_PARAMETER\r\n")

            response = ("RTSP/1.0 200 OK\r\nCSeq: %s\r\nServer: AirTunes/366.0\r\n%s\r\n"
                        % (cseq, extra)).encode()
            conn.sendall(response + payload)
            del body


def write_summary():
    """Leaves the run behind in a form raop_compare.py can read.

    Written unconditionally, including when no audio ever arrived: a file full
    of zeroes is a result, and it is the one that says which of two sinks the
    sender never actually fed.
    """
    seqs = state["seqs"]
    stamps = state["stamps"]
    summary = {
        "instance": INSTANCE,
        # Where this run's `at` values sit on the host's monotonic clock. Every
        # `at` is relative to this process's own start, so two summaries cannot
        # be laid side by side without it; CLOCK_MONOTONIC is system-wide, so
        # adding it back puts every instance on one axis.
        "monotonic_start": round(START, 6),
        "mdns_name": SERVICE_NAME,
        "label": LABEL,
        "host_alias": ALIAS,
        "sample_rate": SAMPLE_RATE,
        "rtsp_port": RTSP_PORT,
        "audio_port": AUDIO_PORT,
        "control_port": CONTROL_PORT,
        "timing_port": TIMING_PORT,
        "ssrc": state["ssrc"],
        "audio_packets": state["audio_packets"],
        "first": ({"sequence": seqs[0], "rtp_timestamp": stamps[0]} if seqs else None),
        "last": ({"sequence": seqs[-1], "rtp_timestamp": stamps[-1]} if seqs else None),
        "audio_samples": state["audio_samples"],
        "syncs": state["syncs"],
    }
    path = "raop_probe_%d.json" % INSTANCE
    with open(path, "w") as handle_:
        json.dump(summary, handle_, indent=2)
        handle_.write("\n")
    note("wrote %s (%d audio packets, %d samples, %d syncs)"
         % (path, state["audio_packets"], len(state["audio_samples"]),
            len(state["syncs"])))


# Discovery opens and closes a bare TCP connection every few seconds as a
# liveness probe, so a single accept() lands on that rather than on the stream.
deadline = time.monotonic() + DURATION
try:
    while time.monotonic() < deadline:
        server.settimeout(max(1, deadline - time.monotonic()))
        try:
            conn, addr = server.accept()
        except socket.timeout:
            break
        note("RTSP connection from %s" % (addr,))
        threading.Thread(target=handle, args=(conn, addr[0]), daemon=True).start()
finally:
    seqs = state["seqs"]
    stamps = state["stamps"]
    note("audio packets received: %d" % state["audio_packets"])
    if seqs:
        unique = len(set(seqs))
        note("unique sequences: %d, duplicates: %d" % (unique, len(seqs) - unique))
        note("first seq %d, last seq %d" % (seqs[0], seqs[-1]))
        # Subtracted in 32 bits and then signed, because RTP timestamps wrap and
        # a long session can straddle the wrap. Widening first would turn the
        # step across it into a four-billion-frame jump.
        span_frames = ((stamps[-1] - stamps[0] + 0x80000000) & 0xFFFFFFFF) - 0x80000000
        note("first rtp %u, last rtp %u, span %d frames (%.1fs)"
             % (stamps[0], stamps[-1], span_frames, span_frames / float(SAMPLE_RATE)))
        gaps = sum(1 for a, b in zip(seqs, seqs[1:]) if (b - a) & 0xFFFF != 1)
        note("out-of-order or gapped transitions: %d" % gaps)
        if state["record_at"]:
            span = time.monotonic() - state["record_at"]
            note("rate: %.1f packets/s over %.1fs (44100/352 = 125.3 expected)"
                 % (len(seqs) / span, span))
    note("sync packets received: %d" % len(state["syncs"]))
    write_summary()
    for p in publishers:
        p.terminate()
