#!/usr/bin/env sh
# Reconnect adb to the phone over Wi-Fi, no USB cable involved.
#
# The TLS port changes whenever adbd restarts, so this finds the phone's
# _adb-tls-connect._tcp record with avahi. Not `adb mdns services`: it stops
# answering after a server restart and can't filter by serial.
#
# One-time setup, with a cable once: Developer options -> Wireless debugging ->
# on. A host key authorised over USB counts as paired.
#
#   ./tools/adb_wifi.sh              # connect the phone in AIRTONE_SERIAL, or the only one found
#   ./tools/adb_wifi.sh <serial>     # connect a particular phone by USB serial
#
# Prints the adb target, for Gradle and adb when an emulator is also attached:
#   export ANDROID_SERIAL=$(./tools/adb_wifi.sh)

set -eu

want=${1:-${AIRTONE_SERIAL:-}}

records=$(timeout 10 avahi-browse -rpt _adb-tls-connect._tcp 2>/dev/null | grep '^=;.*;IPv4;' || true)

if [ -z "$records" ]; then
    echo "no _adb-tls-connect._tcp on the network." >&2
    echo "Is wireless debugging still on, and is the phone on the same Wi-Fi?" >&2
    exit 1
fi

if [ -n "$want" ]; then
    records=$(printf '%s\n' "$records" | grep "serial=$want" || true)
    if [ -z "$records" ]; then
        echo "no phone advertising serial=$want." >&2
        exit 1
    fi
fi

count=$(printf '%s\n' "$records" | wc -l)
if [ "$count" -gt 1 ]; then
    echo "several phones are advertising; pass a serial:" >&2
    printf '%s\n' "$records" | sed 's/.*serial=\([^"]*\)".*/  \1/' >&2
    exit 1
fi

# avahi's parsable form is semicolon-separated; host and port are the last two
# fields before the TXT list.
host=$(printf '%s\n' "$records" | cut -d';' -f8)
port=$(printf '%s\n' "$records" | cut -d';' -f9)

adb connect "$host:$port" >&2
printf '%s:%s\n' "$host" "$port"
