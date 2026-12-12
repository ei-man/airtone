#!/usr/bin/env bash
# Run the shipping audio path on a disposable Android 17 emulator and two Docker receivers.
set -euo pipefail
cd "$(dirname "$0")/.."
sdk=${ANDROID_HOME:-$HOME/Android/Sdk}
export ANDROID_SERIAL=emulator-5580
if adb get-state &>/dev/null || adb devices | grep -q "^$ANDROID_SERIAL[[:space:]]"; then
    echo "$ANDROID_SERIAL is busy" >&2
    exit 1
fi
./gradlew :app:assembleFossDebug :app:assembleFossDebugAndroidTest
python3 -c 'import numpy'
work=$(mktemp -d)
lab=at-lab-$$
tap=at-wifi-$$
cleanup() {
    set +e
    if [[ -n ${emulator_pid:-} ]]; then
        kill "$emulator_pid" 2>/dev/null
        wait "$emulator_pid"
    fi
    if [[ -s $work/dhcp.pid ]]; then sudo kill "$(cat "$work/dhcp.pid")"; fi
    if [[ -n ${dhcp:-} ]]; then docker stop -t 1 "$dhcp" >/dev/null; fi
    if [[ -n ${created_tap:-} ]]; then sudo ip tuntap del "$tap" mode tap; fi
    if [[ -n ${network:-} ]]; then docker network rm "$network" >/dev/null; fi
    rm -f "$work/dhcp.pid" "$work/emulator.log"
    rmdir "$work"
}
trap cleanup EXIT
network=$(docker network create --internal --subnet 172.30.77.0/24 \
    -o com.docker.network.bridge.name="$lab" "$lab")
sudo ip tuntap add dev "$tap" mode tap user "$(id -un)"
created_tap=yes
sudo ip link set "$tap" master "$lab" up
# DHCP runs only inside this container's network namespace. No host LAN interface.
dhcp=$(docker run --rm -d --network "$lab" alpine:3 sleep infinity)
sudo nsenter -t "$(docker inspect -f '{{.State.Pid}}' "$dhcp")" -n dnsmasq \
    -C /dev/null -p 0 --dhcp-range=172.30.77.200,172.30.77.210,1h \
    --leasefile-ro --pid-file="$work/dhcp.pid"

# Netsim's default packet streamer silently bypasses -wifi-tap.
"$sdk/emulator/emulator" "@${AVD:-airtone-demo}" -feature -WiFiPacketStream \
    -port 5580 -no-window -no-snapshot -read-only -gpu swiftshader -no-audio \
    -wifi-tap "$tap" -wifi-tap-script-up /bin/true -wifi-tap-script-down /bin/true \
    >"$work/emulator.log" 2>&1 &
emulator_pid=$!
until [[ $(adb shell getprop sys.boot_completed 2>/dev/null) == 1 ]]; do
    if ! kill -0 "$emulator_pid" || (( SECONDS > 240 )); then
        tail -40 "$work/emulator.log" >&2
        exit 1
    fi
    sleep 1
done
adb shell svc data disable
adb shell settings put global captive_portal_mode 0
adb shell settings put system screen_off_timeout 1800000
adb install -r -g app/build/outputs/apk/foss/debug/app-foss-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/foss/debug/app-foss-debug-androidTest.apk
python3 -u tools/playback.py --serial "$ANDROID_SERIAL" --network "$lab" "$@"
