# AirTone

Play your Android phone's audio on AirPlay and DLNA speakers.

AirTone streams whatever your phone is playing, from any app, to speakers on your Wi-Fi: AirPlay 2 and AirPlay 1 receivers (AV receivers, Sonos, shairport-sync and the like) and UPnP/DLNA renderers. Several speakers can play together in sync.

## Features

- **Any app, or just one.** Stream everything the phone plays, or pick a single app.
- **Several speakers at once**, kept in step on one shared clock, with a volume slider for each.
- **Lossless.** ALAC over AirPlay, uncompressed WAV over DLNA.
- **Quick Settings tile**, to start streaming in two taps without opening the app.
- **Private.** No accounts, no servers, no tracking. See the [privacy policy](PRIVACY.md).

## Requirements

- Android 10 or newer.
- Speakers on the same network as the phone.

Android asks for permission to share your screen each time you start. That is the only permission Android offers for recording app audio; AirTone never looks at the screen.

### Not supported

- AirPlay 2 speakers that require HomeKit pairing or a PIN, or that only accept PTP timing (which needs root on Android). Many of these still work over AirPlay 1, which AirTone falls back to.
- Video, screen mirroring and photos.
- Apps that block audio capture. A few do, mostly for copy-protected content, and they stay silent on the speakers.

## Two builds

| | Google Play | Side-loaded (`foss`) |
|---|---|---|
| Streaming, all features above | ✓ | ✓ |
| Volume keys control the speakers even while the app you're streaming is on screen | | ✓, needs an accessibility permission |
| Skip Android's screen-sharing prompt | | ✓, set up once through adb or [Shizuku](https://shizuku.rikka.app/) |

Google Play's rules don't allow those two extras, so they exist only in the side-loaded build.

## Building

```bash
git clone --recurse-submodules https://github.com/ei-man/airtone
cd airtone
./gradlew :app:assembleFossDebug
./gradlew :app:assemblePlayDebug
```

Gradle needs the JDK bundled with Android Studio, and the SDK location in `local.properties`.

With [just](https://just.systems/) installed, run `just` to list the development commands.
`just build` builds both debug APKs and `just test` runs the JVM suite.
`just check` also streams audio from an Android emulator to two virtual speakers.
See the [playback setup](tools/e2e/README.md) for Linux prerequisites and
[AGENTS.md](AGENTS.md) for developer notes.

The recipes use `JAVA_HOME` if set, otherwise they look for Android Studio's JDK
under `/opt/android-studio/jbr`. Set `ANDROID_HOME` or use `sdk.dir` in
`local.properties` to select the SDK.

## License

AirTone is free software, licensed under the GNU General Public License version 3 only (GPL-3.0-only). See [LICENSE](LICENSE). The open-source libraries it uses are listed in the app under Settings → Libraries used.

AirPlay is a trademark of Apple Inc., registered in the U.S. and other countries and regions. AirTone is not affiliated with Apple.
