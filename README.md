# AirTone

An Android app to play your phone's audio on AirPlay and DLNA speakers.

Stream music, podcasts and other app audio over Wi-Fi. Play on multiple speakers in sync, even when mixing AirPlay 1, AirPlay 2 and DLNA.

[![Download the FOSS APK from GitHub](https://img.shields.io/github/v/release/ei-man/airtone?label=Download%20FOSS%20APK&color=16864b&logo=github)](https://github.com/ei-man/airtone/releases/latest)

> **Help test AirTone on Google Play**
>
> Have an AirPlay or DLNA speaker? I'd love to hear how AirTone works with yours.
>
> 1. [Join the testers group](https://groups.google.com/g/airtone-testers) with your Google Play account.
> 2. [Opt in on Google Play](https://play.google.com/apps/testing/com.airtone).
> 3. Try AirTone with your speakers and [share your experience](https://github.com/ei-man/airtone/discussions/1).
> 4. Stay opted in for at least **14 days**.
>
> Prefer private feedback? Open [AirTone in the Play Store](https://play.google.com/store/apps/details?id=com.airtone) and tap **Write feedback** under **Private feedback to developer**.
>
> Thanks for helping me get AirTone ready for Google Play! ❤️

<p>
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/1.png" width="30%" alt="Playing audio in the kitchen">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/2.png" width="30%" alt="Kitchen and living room playing in sync with individual and group volume controls">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/3.png" width="30%" alt="AirTone Quick Settings tile and streaming notification">
</p>

## Features

- Play on several speakers in sync.
- Create and save speaker groups.
- Start streaming from the Quick Settings tile.
- Lossless audio with ALAC over AirPlay and uncompressed WAV over DLNA.
- Choose the audio source — all phone audio or specific apps.
- Set the volume before starting the stream.
- Choose from 12 themes.
- Hide unwanted speakers.
- Audio stays on your network. No accounts, ads or tracking. See the [privacy policy](PRIVACY.md).

## Getting started

1. Install AirTone from the Google Play test above or [download the FOSS APK](https://github.com/ei-man/airtone/releases/latest) and open it on your phone. [Compare editions](#google-play-vs-foss) before switching.
2. Connect to the speakers' Wi-Fi, open AirTone and grant the requested permissions.
3. Play music, turn on a speaker in AirTone and accept Android's sharing prompt. Turn on another speaker to join it.

Android requires microphone and screen-sharing permissions to capture app audio. AirTone never records your microphone or screen.

## Requirements

- Android 10 or newer. The FOSS APK requires a 64-bit ARM device.
- Speakers on the same network as the phone.

### Limitations

- AirTone can't use AirPlay 2 with speakers that require HomeKit pairing, a PIN or PTP timing. These speakers may still work over AirPlay 1 or DLNA.
- AirTone streams audio only. It doesn't mirror your screen or send photos or video.
- Apps that block audio capture will be silent on the speakers.

## Troubleshooting

| Symptom | Try this |
|---|---|
| No speakers appear | Check Wi-Fi, local network access and whether guest Wi-Fi isolates devices. Pull down to search again. |
| Speakers appear but won't connect | Check that your VPN allows local traffic. If the speaker offers both protocols, stop it and try the other in its settings. |
| Connected but silent | Check the selected audio source. Try another app that allows playback capture. |
| A DLNA speaker sounds early or late | While two speakers play, open the DLNA speaker’s **Sync offset** and choose **Play sync clicks**. Adjust until the clicks sound like one. |

## Google Play vs FOSS

| | Google Play | FOSS |
|---|---|---|
| One speaker and four themes | Free | Included |
| Multiple speakers and saved groups | Pro | Included |
| Four more themes | Supporter (includes Pro) | Included |
| All twelve themes | Patron (includes Supporter) | Included |
| Adjust speaker volume with the phone's buttons, even with the screen off | ✓ | ✓ |
| Optional accessibility service for more reliable volume control in other apps | | ✓ |
| Skip Android's screen-sharing prompt | | ✓, set up once through adb or [Shizuku](https://shizuku.rikka.app/) |

In both editions, **Mute phone while streaming** is on by default. It helps the volume buttons control the speakers while you use other apps.

FOSS builds after 1.0.0 can run alongside the Google Play edition. Both appear as **AirTone** and keep separate settings.

The [1.0.0 APK](https://github.com/ei-man/airtone/releases/tag/v1.0.0) still uses Google Play's package name. Switching between that APK and Google Play requires uninstalling AirTone first, which removes local settings.

## Feedback

[Tell me how AirTone works with your speakers](https://github.com/ei-man/airtone/discussions/1) or [ask a question](https://github.com/ei-man/airtone/discussions/categories/general).

You can also [report a bug](https://github.com/ei-man/airtone/issues/new?template=bug.md) or [request a feature](https://github.com/ei-man/airtone/issues/new?template=feature.md).

## Support development

I build AirTone in my spare time. If you enjoy using it, consider supporting its development through [GitHub Sponsors](https://github.com/sponsors/ei-man). ❤️

## Building from source

```bash
git clone --recurse-submodules https://github.com/ei-man/airtone
cd airtone
./gradlew :app:assembleFossDebug
./gradlew :app:assemblePlayDebug
```

The FOSS debug APK is at `app/build/outputs/apk/foss/debug/app-foss-debug.apk`.
Gradle needs the JDK bundled with Android Studio, and the SDK location in `local.properties`.

### Development commands with [just](https://just.systems/)

- `just` lists all development commands.
- `just build` builds both local APKs without debugging or R8.
- `just install` installs both local builds side by side.
- `just install-debug` installs both with debugging enabled.
- `just install-release` installs both with R8 optimisation.
- `just test` runs the JVM tests.
- `just check` runs the JVM tests and streams audio from an Android emulator to two virtual speakers.

The local builds are AirTone Play (`com.airtone.simulator`, simulated purchases)
and AirTone Foss (`com.airtone.foss`). Both can run alongside Google Play (`com.airtone`).
The local and release FOSS builds share a package and settings.

See the [playback setup](tools/e2e/README.md) for Linux prerequisites and
[AGENTS.md](AGENTS.md) for developer notes.

The recipes use `JAVA_HOME` if set, otherwise they look for Android Studio's JDK
under `/opt/android-studio/jbr`. Set `ANDROID_HOME` or use `sdk.dir` in
`local.properties` to select the SDK.

## License

AirTone is free software, licensed under the GNU General Public License version 3 only (GPL-3.0-only). See [LICENSE](LICENSE). The libraries it uses are listed in the app under Settings → Libraries used.

AirPlay is a trademark of Apple Inc., registered in the U.S. and other countries and regions. AirTone is not affiliated with Apple.
