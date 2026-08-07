#!/usr/bin/env sh
# Reconnect adb to the phone over Wi-Fi, no USB cable involved.
#
# Android's wireless debugging picks a fresh TLS port every time adbd restarts,
# so the port cannot be written down anywhere — it has to be discovered. The
# phone advertises it as _adb-tls-connect._tcp; this asks avahi for that record
# and hands the result to `adb connect`.
#
# adb has its own mDNS client (`adb mdns services`) which does the same thing,
# but it silently stops answering — `error: unknown host service 'mdns:services'`
# after a server restart — and it cannot filter by serial. avahi puts the serial
# in the TXT record, so this script targets one specific phone on a network that
# may have several.
#
# One-time setup on the phone, needing a cable exactly once:
#   Developer options -> Wireless debugging -> on.
# The host key authorised over USB already counts as paired, so the pairing code
# is not needed. The toggle survives reboots as long as the phone rejoins the
# Wi-Fi network it was enabled on.
#
#   ./tools/adb_wifi.sh              # connect the phone in AIRTONE_SERIAL, or the only one found
#   ./tools/adb_wifi.sh <serial>     # connect a particular phone by USB serial
#
# Prints the adb target on success, so a shell can capture it:
#   export ANDROID_SERIAL=$(./tools/adb_wifi.sh)
# which matters because Gradle and bare `adb` both refuse to guess when an
# emulator is also attached.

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
