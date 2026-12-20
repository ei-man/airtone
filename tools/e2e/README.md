# Playback tests

```bash
just e2e                 # core flow including volume
just fresh               # fresh Play install and system prompts on Android 17
just e2e-watch           # keep the lab, Enter to rebuild and rerun
just e2e --repeat 3      # three fresh sessions
just e2e recovery        # run one named test
just e2e-all             # AirPlay scenarios on three isolated emulators
```

The direct equivalent of `just e2e` is `tools/e2e/emulator.sh`.
Use `--watch` or `--all` on that script for the other modes.

Use the normal project JDK and Android SDK, adb on PATH, an English Android
17 Google APIs x86_64 AVD with KVM (`AVD=airtone-demo` by default), Python 3
with NumPy, Docker Engine, iproute2, nsenter, dnsmasq and sudo. Start with a
clean AVD, default settings and no lock PIN. The runner uses read-only instances
on emulator ports 5582, 5584 and 5586 and private networks 172.30.78.0/24
through 172.30.80.0/24. It accepts the Android sharing prompt on emulators.

`PlaybackTest` uses JUnit and UI Automator. Pick one or more test names
after `just e2e` to run them sequentially on one emulator.

| Test | What must happen |
| --- | --- |
| playback | Discover two speakers, play on one, join in sync, change individual and group levels, remove each, stop |
| freshInstall (run alone via `just fresh`) | Decline notifications, start without another prompt, verify AirTone’s audio selection wins over Android’s screen choice, enable notifications mid-stream and verify they appear before changing speakers, dismiss the support sheet, decline then activate the trial and stop from the notification |
| keepSharing | Stop audio, switch rooms without a prompt, then verify expiry and explicit Stop both require consent again |
| cancelAndRetry | Cancel Android's sharing prompt, then successfully start and stop |
| phoneVolume | Mute phone output, route volume keys to the speaker, restore phone volume |
| background | Keep streaming with the screen off and stop from the notification |
| switchSource | Hear two apps, select each alone, select both explicitly and return to all audio |
| savedGroup | Save the pair, stop, hide and restore a member, start together with one grant, hear sync and delete the preset |
| calibration (mixed or DLNA) | Hear clicks on both receivers, cancel to restore music and see guidance when the source goes silent |
| recovery | Keep playing on one speaker during an outage on the other, then regain sync |

By default the desktop starts two Shairport Sync receivers per emulator. The Android test
asks the desktop over adb reverse to verify each checkpoint. The listener
waits for a fresh second of decoded AirPlay 1 audio, identifies each music
app by its pitch sweep and checks that excluded audio disappears. To estimate
sync, it compares the latest second at both decoders on the same host clock
and allows 20 ms median difference across seven samples. This cannot measure
acoustic delay, catch every brief dropout or distinguish delays of an entire
four-second music loop.

## Same core flow on a phone

Choose two available speakers whose controls fit on screen. Stop other media,
unlock the phone, allow AirTone Foss permissions and select All audio. Keep the
phone volume low. This updates only AirTone Foss to the debug build, plays
a rising tone and changes remembered speaker levels to roughly 20, then lower.

```bash
export ANDROID_SERIAL="your-adb-serial"
just e2e-phone "Office" "Kitchen"
```

Use the exact speaker names. Accept Android's prompts yourself and confirm
what you hear at each step. The runner closes the apps on exit. No microphone
recording is involved.

For automated decoder checks on a phone with these APKs installed, run
`python3 tools/e2e/playback.py --serial "$ANDROID_SERIAL" --package com.airtone.foss --network NAME`
on an existing Docker network where each container has its own address
reachable from the phone and multicast discovery works. The emulator's
private bridge is isolated from the phone.

## Receiver and Android coverage

`just e2e-matrix` repeats the core flow on Play on Android 10, two DLNA
renderers, and one AirPlay 1 plus one DLNA renderer. The latter two runs use
FOSS on Android 17. Run individual cases with:

```bash
AVD=airtone-29 FLAVOR=play just e2e
just e2e --mode dlna
just e2e --mode mixed
just e2e-phone "Office" "Kitchen" --airplay2
```

Create an English API 29 Google APIs x86_64 AVD named `airtone-29` for the
first case. It uses a network tap because the older emulated Wi-Fi uses NAT.
The DLNA stand-in answers SSDP, handles UPnP transport and volume, and pulls
the real WAV at its declared rate. Run it only on the private test bridge.
Shairport's stdout buffer is set to the 250 ms latency it advertises so
the receivers expose comparable playback positions.

The last command needs an AirPlay 2 speaker first. It checks the current
app process's negotiated protocol before accepting the listening check.
An AirPlay 1 fallback fails the test. [Shairport Sync’s AirPlay 2 receiver](https://github.com/mikebrady/shairport-sync/blob/master/rtsp.c) rejects NTP streams, so it cannot cover that case. The second speaker can use any
supported protocol.

## Sustained playback

`just soak` holds the core flow at two speakers for an hour. Use
`just soak 90` for a short run. Allow about 1.3 GB of temporary storage per
hour for the two decoded streams. The runner samples sweep continuity and
relative timing, reports interruptions and time to recover, and prints
process memory and AirTone's half-minute health readings including CPU,
capture gaps, drift, reconnects and lost audio. Sampling can miss short
glitches. A detected receiver failure makes the test fail after monitoring.

For whole-phone battery readings, use wireless adb with the phone unplugged
and `just e2e-phone "Office" "Kitchen" --soak 3600`. Keep the phone unlocked
for the controls at the end. Real speakers require listening checks before
and after the interval. Only virtual receivers provide decoded measurements.
