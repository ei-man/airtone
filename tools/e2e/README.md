# Playback tests

## Running tests

Run `just e2e` from the repository root to stream from an Android emulator
to two virtual AirPlay 1 speakers. The test handles Android's prompts.

1. Follow [Building from source](../../README.md#building-from-source). On Linux,
   install `just`, KVM, Docker Engine, Python 3 with NumPy, iproute2, nsenter,
   dnsmasq and sudo. Make sure `adb` is on your PATH.
2. Create an English Android 17 Google APIs x86_64 virtual device named
   `airtone-demo` with default settings and no lock PIN. For `just e2e-matrix`,
   also create an Android 10 device named `airtone-29`.
3. Choose a command below. The [runner](emulator.sh) starts read-only emulators
   and isolates the receivers on private Docker networks.

| Command | When to use it |
| --- | --- |
| `just e2e` | Check the core two-speaker flow |
| `just e2e recovery` | Run one scenario by name |
| `just e2e --repeat 3` | Repeat playback three times with the same app data |
| `just e2e-watch` | Keep the emulator running and press Enter to rebuild and repeat |
| `just fresh` | Check the Play edition from first launch on Android 17 |
| `just e2e-all` | Run the AirPlay scenarios across three emulators |
| `just e2e-matrix` | Run `just fresh`, Play on Android 10, two DLNA speakers and a mixed pair |
| `just soak` | Monitor two speakers for an hour. Allow 1.3 GB of temporary space or try `just soak 90` for 90 seconds |

### Receiver tests

For AirPlay handshake failures, start with `RaopSessionTest`. For group
playback, use `SpeakerGroupTest`. Both run with `just test`. To check the
AirPlay 1 sender against Shairport Sync in Docker, run the following command.

```bash
AIRTONE_SHAIRPORT=1 ./gradlew :core:protocol:test --tests '*ShairportSyncInteropTest' --rerun
```

## Test scenarios

Pass names to `just e2e` to run scenarios in order, for example
`just e2e playback switchSource`. Run `freshInstall` separately with `just fresh`.

| Scenario | What it checks |
| --- | --- |
| `playback` | Start on one speaker, add another in sync, adjust individual and group volume, remove each speaker |
| `freshInstall` | Decline notifications, select app audio, enable notifications mid-stream, decline the trial and then activate it |
| `keepSharing` | Switch speakers without a prompt and check consent after expiry or an explicit stop |
| `cancelAndRetry` | Cancel Android's sharing prompt and try again |
| `phoneVolume` | Mute the phone, adjust speaker volume with the keys and restore phone volume |
| `background` | Check playback with the screen off and stop from the notification |
| `switchSource` | Hear each app alone, both together and all audio |
| `savedGroup` | Save and rename a group, hide and restore a member, play in sync and delete the group |
| `calibration` | Hear sync clicks, cancel to restore music and check the silent-source warning |
| `recovery` | Check the other speaker during an outage and verify sync after reconnection |

Calibration needs a DLNA speaker. Run `just e2e --mode mixed calibration`
for AirPlay and DLNA or `just e2e --mode dlna calibration` for two DLNA speakers.

## Testing with real speakers

The phone runner installs the FOSS debug build and runs only `playback`.
It plays a rising tone and changes remembered speaker levels to about 20,
then lower. Keep phone volume low and stop other media before starting.

1. Unlock the phone, grant AirTone Foss its permissions and select **All audio**.
2. Pick two speakers whose controls fit on screen. Use their exact names below.
3. Accept Android's prompts and confirm what you hear in the terminal.
   The test closes the apps when it finishes.

```bash
export ANDROID_SERIAL="your-adb-serial"
just e2e-phone "Office" "Kitchen"
```

Add `--airplay2` to require AirPlay 2 on the first speaker. Falling back to
AirPlay 1 fails the test. For a longer listen, add `--soak 3600` and keep
the phone unlocked for the final controls. The test never uses the microphone.

To test one speaker directly from the desktop, see
[LiveReceiverTest](../../core/protocol/src/test/kotlin/com/airtone/protocol/LiveReceiverTest.kt).
It changes the speaker volume and needs inbound UDP for clock queries.

## How audio verification works

[PlaybackTest](../../app/src/androidTest/kotlin/com/airtone/PlaybackTest.kt) drives
the UI. At each checkpoint the [desktop listener](shairport.py) checks a fresh
second of decoded audio. Each test app plays a different pitch sweep, so the
listener can tell which apps are audible. It checks the left channel only.

For sync, the listener compares the two outputs seven times on the same host
clock. The median offset must be at most 20 ms. This measures decoder output.
It cannot measure acoustic delay, detect every dropout or distinguish a delay
of exactly one four-second loop. Real speakers require listening by ear.

## Troubleshooting

- **Wireless adb disconnected** — On a trusted network, reconnect a paired
  phone with `export ANDROID_SERIAL="$(just wifi)"`.
- **Speakers appear but won't connect** — On Android 17, allow local network
  access in Settings. Check whether a VPN routes local traffic.
- **No sharing prompt** — Stop sharing completely. To undo the FOSS shortcut,
  run `adb shell cmd appops set com.airtone.foss PROJECT_MEDIA default`.
- **A control is missing** — Run `just ui` and look for the test tag or, in
  a dialog or sheet, the visible label.
- **Discovery differs between Android versions** — Select an Android 17 phone
  with `ANDROID_SERIAL` and run `./gradlew :core:discovery:connectedDebugAndroidTest`
  to compare AirTone's mDNS lookup with Android's. To try the older lookup in
  FOSS debug, run `adb shell run-as com.airtone.foss touch files/force_own_lookup`
  and restart AirTone. Replace `touch` with `rm` and restart to undo it.
