#!/usr/bin/env python3
"""A fake RAOP receiver that deliberately provokes retransmissions.

Real hardware only asks for a resend when the network actually loses a packet,
which cannot be arranged on demand. This sink completes the handshake, watches
the audio stream, and then asks for packets back: one it knows the sender still
holds, and one far enough in the past that the ring must have evicted it. It
then checks what comes back on the control channel.

Run with the host address as the first argument:
    python3 raop_probe.py 192.168.2.214 [seconds] [silent-after]

`silent-after` reproduces the other fault this sink exists for: a receiver that
keeps taking audio while its control channel dies. Given a number of seconds, it
answers the handshake normally and then, that long after RECORD, stops replying
to RTSP entirely — never closing the socket, never sending a clock query, still
reading every audio packet. That is precisely what a Denon on the test network
did, ten seconds into every session, and it is the case the sender must ride out
instead of tearing down a stream that was playing.

Not simulated by unplugging anything: the point is that TCP stays up and the
audio keeps arriving, so nothing below the application layer reports a fault.
"""
import socket
import struct
import subprocess
import sys
import threading
import time

HOST = sys.argv[1]
DURATION = int(sys.argv[2]) if len(sys.argv) > 2 else 90
SILENT_AFTER = float(sys.argv[3]) if len(sys.argv) > 3 else None
RTSP_PORT = 1750

state = {
    "seqs": [],          # audio sequence numbers seen, in arrival order
    "resent": {},        # seq -> wrapped packet bytes
    "audio_packets": 0,
    "control_port": None,
    "log": [],
    "record_at": None,
}


def note(message):
    line = "%8.3f %s" % (time.monotonic() - START, message)
    print(line, flush=True)
    state["log"].append(line)


START = time.monotonic()


def udp(port=0):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.bind(("0.0.0.0", port))
    return s


# Fixed ports inside 1714-1764, which is the range ufw already allows on this
# machine. Ephemeral ports are silently dropped by the firewall and the sender
# never notices -- UDP is fire and forget, so the session looks perfectly
# healthy while no audio arrives at all.
audio_sock = udp(1752)
control_sock = udp(1754)
timing_sock = udp(1756)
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
        seq = struct.unpack(">H", data[2:4])[0]
        state["seqs"].append(seq)
        state["audio_packets"] += 1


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
            pass  # sync, once a second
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

# Advertise. An explicit address record is required or avahi publishes the
# docker bridge IPs, which the phone cannot reach.
publishers = [
    subprocess.Popen(["avahi-publish", "-a", "-R", "airtoneprobe.local", HOST]),
    subprocess.Popen([
        "avahi-publish", "-s", "-H", "airtoneprobe.local",
        "001122334466@AirToneProbe", "_raop._tcp", str(RTSP_PORT),
        "txtvers=1", "ch=2", "cn=0,1", "et=0", "sr=44100", "ss=16", "pw=false",
        "vn=65537", "tp=UDP", "vs=130.14", "am=AirPort4,107", "md=0,1,2", "sf=0x4",
    ]),
]
note("advertising AirToneProbe on %s:%d" % (HOST, RTSP_PORT))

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
    note("audio packets received: %d" % state["audio_packets"])
    if seqs:
        unique = len(set(seqs))
        note("unique sequences: %d, duplicates: %d" % (unique, len(seqs) - unique))
        note("first seq %d, last seq %d" % (seqs[0], seqs[-1]))
        gaps = sum(1 for a, b in zip(seqs, seqs[1:]) if (b - a) & 0xFFFF != 1)
        note("out-of-order or gapped transitions: %d" % gaps)
        if state["record_at"]:
            span = time.monotonic() - state["record_at"]
            note("rate: %.1f packets/s over %.1fs (44100/352 = 125.3 expected)"
                 % (len(seqs) / span, span))
    for p in publishers:
        p.terminate()
