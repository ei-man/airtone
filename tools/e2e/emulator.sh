#!/usr/bin/env bash
# Run the shipping audio path on a disposable Android emulator and two Docker receivers.
set -euo pipefail
cd "$(dirname "$0")/../.."
sdk=${ANDROID_HOME:-$HOME/Android/Sdk}
flavor=${FLAVOR:-foss}
case $flavor in
    foss) package=com.airtone.foss ;;
    play) package=com.airtone ;;
    *) echo "Use FLAVOR=foss or play" >&2; exit 2 ;;
esac
build() {
    ./gradlew -q :app:assemble${flavor^}Debug :app:assemble${flavor^}DebugAndroidTest :tools:e2e:music:assembleDebug
}

install_apps() {
    local grant=(-g)
    if [[ ${1:-} == freshInstall ]]; then grant=(); fi
    for apk in app/build/outputs/apk/"$flavor"/debug/app-"$flavor"-debug.apk \
        app/build/outputs/apk/androidTest/"$flavor"/debug/app-"$flavor"-debug-androidTest.apk \
        tools/e2e/music/build/outputs/apk/{low,high}/debug/music-*-debug.apk; do
        adb install -r -t "${grant[@]}" "$apk" >/dev/null
    done
}

if [[ ${1:-} == --refresh && ${ANDROID_SERIAL:-} == emulator-5582 ]]; then
    build
    install_apps
    exit
fi
if [[ ${1:-} == --all ]]; then
    shift
    build
    # Keep one network, emulator and pair of decoders per worker.
    tools/e2e/emulator.sh --worker 0 "$@" recovery &
    a=$!
    tools/e2e/emulator.sh --worker 1 "$@" playback switchSource savedGroup &
    b=$!
    tools/e2e/emulator.sh --worker 2 "$@" cancelAndRetry phoneVolume background keepSharing &
    c=$!
    status=0
    for worker in "$a" "$b" "$c"; do wait "$worker" || status=1; done
    exit "$status"
fi

slot=0
if [[ ${1:-} == --worker ]]; then
    slot=$2
    shift 2
else
    build
fi
port=$((5582 + slot * 2))
subnet=172.30.$((78 + slot))
export ANDROID_SERIAL=emulator-$port
if adb get-state &>/dev/null || adb devices | grep -q "^$ANDROID_SERIAL[[:space:]]"; then
    echo "$ANDROID_SERIAL is busy" >&2
    exit 1
fi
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
network=$(docker network create --internal --subnet $subnet.0/24 \
    -o com.docker.network.bridge.name="$lab" "$lab")
sudo ip tuntap add dev "$tap" mode tap user "$(id -un)"
created_tap=yes
sudo ip link set "$tap" master "$lab" up
# DHCP runs only inside this container's network namespace. No host LAN interface.
dhcp=$(docker run --rm -d --network "$lab" alpine:3 sleep infinity)
sudo nsenter -t "$(docker inspect -f '{{.State.Pid}}' "$dhcp")" -n dnsmasq \
    -C /dev/null -p 0 --dhcp-range=$subnet.200,$subnet.210,1h \
    --leasefile-ro --pid-file="$work/dhcp.pid"

# Android 10 routes emulated Wi-Fi through NAT even with a Wi-Fi tap.
link=wifi
if [[ ${AVD:-} == airtone-29 ]]; then link=net; fi
# Netsim's default packet streamer silently bypasses -wifi-tap.
"$sdk/emulator/emulator" "@${AVD:-airtone-demo}" -feature -WiFiPacketStream \
    -port "$port" -no-window -no-snapshot -read-only -gpu swiftshader -no-audio -cores 4 -skin 540x1200 -dpi-device 200 \
    -"$link"-tap "$tap" -"$link"-tap-script-up /bin/true -"$link"-tap-script-down /bin/true \
    >"$work/emulator.log" 2>&1 &
emulator_pid=$!
# Android can report boot complete before svc data can reach the phone service.
until [[ $(timeout 6 adb shell getprop sys.boot_completed 2>/dev/null) == 1 ]] &&
    timeout 6 adb shell service check phone 2>/dev/null | grep -q ": found"; do
    if ! kill -0 "$emulator_pid" || (( SECONDS > 240 )); then
        tail -40 "$work/emulator.log" >&2
        exit 1
    fi
    sleep 1
done
if [[ $link == net ]]; then adb shell svc wifi disable; else adb shell svc data disable; fi
adb shell wm density 200
adb shell settings put global captive_portal_mode 0
adb shell settings put system screen_off_timeout 1800000
install_apps "$@"
python3 -u tools/e2e/playback.py --serial "$ANDROID_SERIAL" --package "$package" --network "$lab" "$@"
