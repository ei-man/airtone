# Playback tests

```bash
tools/playback.sh                          # core flow including volume
tools/playback.sh --watch                  # keep the lab, Enter to rebuild and rerun
tools/playback.sh --repeat 3               # three fresh sessions
tools/playback.sh recovery                 # run one named test
tools/playback.sh --all                    # six scenarios on three isolated emulators
```

Use the normal project JDK and Android SDK, adb on PATH, an English Android
17 Google APIs x86_64 AVD with KVM (`AVD=airtone-demo` by default), Python 3
with NumPy, Docker Engine, iproute2, nsenter, dnsmasq and sudo. Start with a
clean AVD, default settings and no lock PIN. The runner uses read-only instances
on emulator ports 5582, 5584 and 5586 and private networks 172.30.78.0/24
through 172.30.80.0/24. It accepts the Android sharing prompt on emulators.

`PlaybackTest` uses JUnit and UI Automator. Pick one or more test names
after the script to run them sequentially on one emulator.

| Test | What must happen |
| --- | --- |
| playback | Discover two speakers, play on one, join in sync, change individual and group levels, remove each, stop |
| cancelAndRetry | Cancel Android's sharing prompt, then successfully start and stop |
| phoneVolume | Mute phone output, route volume keys to the speaker, restore phone volume |
| background | Keep streaming with the screen off and stop from the notification |
| switchSource | Hear two apps, select each alone, return to both |
| recovery | Keep playing on one speaker during an outage on the other, then regain sync |

The desktop starts two Shairport Sync receivers per emulator. The Android test
asks the desktop over adb reverse to verify each checkpoint. The listener
waits for a fresh second of decoded AirPlay 1 audio, identifies each music
app by its pitch sweep and checks that excluded audio disappears. To estimate
sync, it compares the latest second at both decoders on the same host clock
and allows 20 ms median difference across seven samples. This cannot measure
acoustic delay, catch every brief dropout or distinguish delays of an entire
four-second music loop.

## Same core flow on a phone

Choose two available speakers whose controls fit on screen. Stop other media,
unlock the phone, allow AirTone's permissions and select All audio. Keep the
phone volume low. This installs the debug build over the existing app, plays
a rising tone and changes remembered speaker levels to roughly 20, then lower.

```bash
export ANDROID_SERIAL="your-adb-serial"
./gradlew :app:assembleFossDebug :app:assembleFossDebugAndroidTest :tools:music:assembleLowDebug
adb install -r app/build/outputs/apk/foss/debug/app-foss-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/foss/debug/app-foss-debug-androidTest.apk
adb install -r tools/music/build/outputs/apk/low/debug/music-low-debug.apk
python3 tools/playback.py --serial "$ANDROID_SERIAL" --speakers "Office" "Kitchen"
```

Use the exact speaker names. Accept Android's prompts yourself and confirm
what you hear at each step. The runner closes the apps on exit. No microphone
recording is involved. For automated decoder checks on a phone, replace
`--speakers "Office" "Kitchen"` with `--network NAME` for an existing Docker
network where each container has its own address reachable from the phone and
multicast discovery works. The emulator's private bridge is isolated from the phone.
