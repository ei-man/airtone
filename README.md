# AirTone

Play your Android phone's audio on AirPlay and DLNA speakers.

AirTone sends music and other app audio over Wi-Fi to AirPlay 2, AirPlay 1 and UPnP/DLNA speakers. You can play on several speakers together, even across protocols.

<p>
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/1.png" width="30%" alt="Playing to a saved group with individual and group volume controls">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/2.png" width="30%" alt="Saved group ready to play">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/4.png" width="30%" alt="Quick Settings speaker controls">
</p>

## Getting started

1. Download the FOSS APK from [Releases](https://github.com/ei-man/airtone/releases) when available, or [build it locally](#building).
2. Open the APK on your phone. If asked, allow installation from the app that opened it.
3. Join the speakers' Wi-Fi, open AirTone and grant the requested permissions.
4. Play music, turn on a speaker in AirTone and accept Android's sharing prompt. Turn on another speaker to join it.

## Features

- **Choose the source.** The default is **All audio**. To limit playback, check one or more apps and tap **Apply**.
- **Hide unused speakers** from the speaker menu. Expand **Hidden** to restore them even when offline.
- **Several speakers at once**, kept in step on one shared clock, with a volume slider for each. Tap **Save group** while playing to start the same speakers together next time. Use the group menu to rename it. Tap **Keep balance** or **Same level** under the group name to change how the group slider works. After changing speakers, choose **Update saved group** in the group menu.
- **Switch connections** in a playing speaker’s menu when it offers both AirPlay and DLNA. Only that speaker reconnects.
- **Set the volume before connecting** with each speaker’s slider on the main screen.
- **Preview themes** in Settings → Look → Theme. Try the sliders without changing playback, then tap **Apply**.
- **Lossless.** ALAC over AirPlay, uncompressed WAV over DLNA.
- **Quick Settings tile**, to start streaming in two taps without opening the app.
- **Private.** Audio stays on your network. No accounts, ads or tracking. See the [privacy policy](PRIVACY.md).

## Requirements

- Android 10 or newer.
- Speakers on the same network as the phone.

Android asks to share your screen so AirTone can capture app audio. AirTone never reads the screen or uses the microphone. To move playback between compatible speakers without another prompt, turn on the new speaker before turning off the old one.

Alternatively, choose **Settings → Keep screen sharing active**. The default is **Off**. Choose **10 seconds**, **Custom** or **Until stopped** to keep Android’s sharing session open between speakers. Audio capture and phone muting end when the last speaker is switched off. Tap **Stop now** or the notification’s **Stop** action to end sharing immediately. Android can also end sharing.

### Not supported

- AirPlay 2 speakers that require HomeKit pairing or a PIN, or that only accept PTP timing (which needs root on Android). Many of these still work over AirPlay 1, which AirTone falls back to.
- Video, screen mirroring and photos.
- Apps that block audio capture. A few do, mostly for copy-protected content, and they stay silent on the speakers.

### Tested receivers

| Receiver | What we checked |
|---|---|
| Shairport Sync | AirPlay 1 playback, volume, joining in sync and reconnecting on Android emulators |
| Sonos One | AirPlay 2 handover to another sender on hardware |
| Denon AVC-X3800H and Sonos One | DLNA discovery using device descriptions captured from these models |
| Virtual DLNA renderer | Live WAV playback and volume, including a mixed group with Shairport Sync |

The [playback tests](tools/e2e/README.md) compare decoded audio. Actual output delay depends on the speaker.

## Troubleshooting

| Symptom | Try this |
|---|---|
| No speakers appear | Check Wi-Fi, local network access and whether guest Wi-Fi isolates devices. Pull down to search again. |
| Speakers appear but won't connect | Check that your VPN allows local traffic. If the speaker offers both protocols, stop it and try the other in its settings. |
| Connected but silent | Check the selected audio source. Try another app that allows playback capture. |
| A DLNA speaker sounds early or late | While two speakers play, open the DLNA speaker’s **Sync offset** and choose **Play sync clicks**. Adjust until the clicks sound like one. |

For a reproducible problem, [report a bug](https://github.com/ei-man/airtone/issues/new?template=bug.md).
Remove personal information from any log excerpts before sharing them.

## Two builds

| | Google Play | Side-loaded (`foss`) |
|---|---|---|
| One speaker and four themes | Free | Included |
| Multiple speakers and saved groups | Pro | Included |
| Four more themes | Supporter (includes Pro) | Included |
| All twelve themes | Patron (includes Supporter) | Included |
| Volume keys control the speakers even while the app you're streaming is on screen | | ✓, needs an accessibility permission |
| Skip Android's screen-sharing prompt | | ✓, set up once through adb or [Shizuku](https://shizuku.rikka.app/) |

On Google Play, adding a second speaker offers a free seven-day Patron trial. Choose **Activate trial** to continue or **Not now** to keep playing on one speaker. The trial starts when two speakers play together. No payment details or automatic charge. If you upgrade during the trial, your plan is yours for life and you can keep trying the remaining themes until the trial ends. After the trial, an existing stream can finish and saved groups stay on your phone. The next group session requires Pro or higher. All themes can be previewed for free. Upgrades are one-time purchases. AirTone checks your Google Play purchases automatically when you return to the app. Open **Settings → Support** to upgrade or retry a failed check. The side-loaded build contains no billing library.

Both builds use the same Android package name. Switching between differently signed builds requires uninstalling first, which removes local settings.

## Building

```bash
git clone --recurse-submodules https://github.com/ei-man/airtone
cd airtone
./gradlew :app:assembleFossDebug
./gradlew :app:assemblePlayDebug
```

The FOSS debug APK is at `app/build/outputs/apk/foss/debug/app-foss-debug.apk`.
Gradle needs the JDK bundled with Android Studio, and the SDK location in `local.properties`.

With [just](https://just.systems/) installed, run `just` to list the development commands.
`just build` builds two local APKs without debugging or R8. `just install`
installs them side by side as AirTone Play (`com.airtone.simulator`, simulated
purchases) and AirTone Foss (`com.airtone.foss`). Both can stay installed
alongside the Google Play download (`com.airtone`).
Use `just install-debug` for debugging or `just install-release` to test R8
optimisation. All three use the same local purchase simulator in Play.
The production Play release always uses Google Play Billing.

`just test` runs the JVM suite.
`just check` also streams audio from an Android emulator to two virtual speakers.
See the [playback setup](tools/e2e/README.md) for Linux prerequisites and
[AGENTS.md](AGENTS.md) for developer notes.

The recipes use `JAVA_HOME` if set, otherwise they look for Android Studio's JDK
under `/opt/android-studio/jbr`. Set `ANDROID_HOME` or use `sdk.dir` in
`local.properties` to select the SDK.

## License

AirTone is free software, licensed under the GNU General Public License version 3 only (GPL-3.0-only). See [LICENSE](LICENSE). The libraries it uses are listed in the app under Settings → Libraries used.

AirPlay is a trademark of Apple Inc., registered in the U.S. and other countries and regions. AirTone is not affiliated with Apple.
