# Two-speaker playback

```bash
tools/playback.sh
tools/playback.sh --volume --recovery --repeat 2
```

The same scenario finds two speakers, starts on one, adds the other, checks
sync, removes the first while the second keeps playing, and stops the last.
Repeats reuse the running app and receivers. Each run starts a new stream.

## Automated run on Linux

Use the project's normal JDK and Android SDK, adb on PATH, an English Android
17 Google APIs x86_64 AVD with KVM (`AVD=airtone-demo` by default), Python 3
with NumPy, Docker Engine, iproute2, nsenter, dnsmasq and sudo. Leave emulator
port 5580 and subnet 172.30.77.0/24 free. Use a clean AVD with default settings.
The runner boots a read-only instance, connects its Wi-Fi to an internal Docker
bridge, installs the FOSS debug APK and the test music APK, and accepts Android's
screen-sharing prompt. It removes the temporary network and receivers on exit.

Two Shairport Sync containers decode AirPlay 1. Each checkpoint samples fresh
output and checks for the rising pitch from the separate Android music app.
When both play, the runner compares the latest second of each recording on
the same host, allowing 20 ms median difference across seven samples for
buffered output. This estimates decoder alignment. It cannot measure acoustic
delay, catch every brief dropout, or distinguish delays of an entire four-second
music loop.

- `--volume` compares individual and group changes in the decoded sound.
- `--recovery` pauses one receiver until Android reports reconnection in
  progress, checks the other is playing, resumes the first and checks sync again.

## Same scenario on a phone

Choose two available speakers whose controls fit on screen. Stop other media,
unlock the phone, allow AirTone's permissions and select All audio. Keep the
phone volume low. The test plays a rising tone and changes remembered speaker
levels to roughly 20. The optional volume test lowers them further.

```bash
export ANDROID_SERIAL="your-adb-serial"
./gradlew :app:assembleFossDebug :app:assembleFossDebugAndroidTest
adb install -r app/build/outputs/apk/foss/debug/app-foss-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/foss/debug/app-foss-debug-androidTest.apk
python3 tools/playback.py --serial "$ANDROID_SERIAL" --speakers "Office" "Kitchen"
```

Use the exact speaker names. Accept Android's prompts yourself and confirm
what you hear in the terminal at each step. The runner closes both apps on
exit. No microphone recording is involved.

For automated audio checks on a phone, replace `--speakers "Office" "Kitchen"`
with `--network NAME` for an existing Docker network where each container has
its own address reachable from the phone and multicast discovery works.
The emulator's private bridge is isolated from the phone.
