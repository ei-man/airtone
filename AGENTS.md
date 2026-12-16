# AirTone

An Android app that streams the phone's audio to AirPlay 2, AirPlay 1 (RAOP)
and UPnP/DLNA speakers on the local network, to several at once in sync. It is
headed for Google Play and is open source under GPL-3.0-only.

User-facing overview: `README.md`.

## Scope

AirPlay 2 with transient pairing and NTP timing, AirPlay 1, DLNA
(AVTransport + RenderingControl, live WAV over HTTP).

**Receiver-agnostic only.** No vendor-specific features or workarounds. A
receiver misbehaving on Wi-Fi is far more often its own weak link than a
protocol quirk: check its signal before changing protocol code.

## Owning the code

The owner decides what the app does. Keeping the code in shape is the agent's
job, without being asked. The bar: good enough to publish as open source as it
stands, and clear to the next agent starting cold with only this file.

- **Make the change fit, or change the code so it fits.** Before a feature or
  fix, check whether it fits the current structure. If it would add another
  special case, another flag on shared state, or another branch to a long
  function, restructure first: its own commit, same behaviour, tests passing.
  Then add the change. No permission needed; the commit message says what
  moved and why.
- **Hints that a restructure may be due**, not rules: a file too long to hold
  in mind at once, state that several features write, or a race between the
  app's own components. Judge each case; a long file that reads well can stay.

## Tests

- **Tests check behaviour the way production sees it.** Drive real components
  against stand-ins for the outside world only: a fake receiver on loopback, a
  real HTTP server, a real decoder (`RaopSessionTest`,
  `ShairportSyncInteropTest`). A failing test should name something a listener
  or a receiver would notice.
- Extend an existing playback scenario for changes a listener can hear.
  Keep fast JVM coverage for protocol behaviour and hard-to-reproduce failures.
- **No tests of internals.** No mocks of the app's own classes, no checking
  which function ran or how state is stored. A restructure that keeps
  behaviour must not break a test; if one breaks, the test was wrong. Rewrite
  or delete such tests when you meet them.
- **A bug fix starts with a test that reproduces it as it happened**, like
  `NsdRaopDiscoveryTest.startsAgainAfterStoppingMidProbe`.

## Layout

```
app/            Compose UI, StreamingService/Controller, SpeakerGroup, settings
app/src/foss/   Side-loaded build only: volume-key accessibility service, Shizuku
app/src/play/   Plan, upgrade screens and stubs for the foss-only pieces
app/src/googlePlay/  Google Play billing, including normal Play debug builds
app/src/simulator/   Local checkout for side-by-side Play builds and opt-in Play debug
core/model/     Pure JVM: domain types, RTP clock, DriftController, ProtocolLog
core/discovery/ mDNS (NsdManager on Android 14+, own lookup below) and SSDP discovery
core/protocol/  Pure JVM: AirPlay 1 and 2, RTSP, packets, NTP timing
core/dlna/      Pure JVM: SSDP, SOAP, live WAV server, DlnaSession
core/audio/     MediaProjection capture, resampling, packetisation and SinkGroup
native/         JNI over ALAC and libsamplerate (git submodules)
tools/          Desktop helpers; each opens with a docstring
```

## Build and test

```bash
just                  # list the commands
just build            # both local APKs without debugging or R8
just test             # JVM tests
just check            # JVM tests and core playback
just e2e-all          # AirPlay scenarios on three isolated emulators
just e2e-matrix       # Android 10 Play, DLNA and mixed receivers
just soak             # one hour of continuous two-speaker playback
just release-check    # releaseChecks, Shairport interop and all playback scenarios
just install          # update both phone builds side by side
just install-debug    # same local apps with debugging
just install-release  # same local apps with R8 optimisation
just logs             # follow the AirTone tag
```

The Gradle wrapper still works directly. Pushes to main and pull requests
run `./gradlew test`. Release CI runs `./gradlew releaseChecks`.
The justfile finds Android Studio's JDK at `/opt/android-studio/jbr` when
`JAVA_HOME` is unset.

- **Gradle needs the JDK bundled with Android Studio (JBR)**, via `JAVA_HOME`
  or `org.gradle.java.home`. The SDK path is in the untracked
  `local.properties`.
- **ALAC and libsamplerate are unmodified submodules** under
  `native/src/main/cpp/third_party`, pinned to upstream `c38887c` and tag
  `0.2.2`. Clone with `--recurse-submodules`, or run
  `git submodule update --init`. `CMakeLists.txt` compiles only the files it
  needs and supplies its own `config.h`, so keep local changes out of them.
- The production resampler uses MEDIUM. Release libraries omit the other
  coefficient tables. The phone's `NativeDspTest` exercises the same converter.
- **Version pins carry their reason** in `gradle/libs.versions.toml` and the
  build files. Read it before bumping one: CMake stays on 3.x for
  libsamplerate.
- **Use `just install-release` for phone updates.** It installs both optimized local APKs with
  `-PsideBySide`. AirTone Play (`com.airtone.simulator`, simulated purchases) and
  AirTone Foss (`com.airtone.foss`) have separate data and permissions.
  Use the corresponding package name for adb commands, including PROJECT_MEDIA.
  Opt-in `-PsimulatePurchases` Play debug builds also use `com.airtone.simulator`.
  Normal builds, emulator scenarios and releases keep `com.airtone` (AirTone).
  Local fast and optimized builds exist only with `-PsideBySide`. Production
  Play release always uses Google Billing. All build types use the release key when `AIRTONE_KEYSTORE` or
  `~/.secrets/airtone/signing.env` is present.
- **Robolectric runs at `sdk = 36`**, and the unit tests need
  `--add-exports java.base/jdk.internal.access` (in `app/build.gradle.kts`).
- Get the changelog number with `./gradlew -q :app:printVersionCode -PappVersion=X.Y.Z`.
  Minor and patch each have two decimal places (0–99).
- **Releases: write `changelogs/<versionCode>.txt`, which the stores and the
  GitHub Release show, then run `just release X.Y.Z`.** It runs
  `releaseChecks`, sets `appVersion` in `gradle.properties`, redraws the store
  images, commits both and pushes. That change starts
  `.github/workflows/release.yml`: it fails if the images don't match, runs
  `releaseChecks` again, tags `vX.Y.Z`, publishes the signed `foss` APK and
  keeps the Play bundle as an artifact. After a failed run, push the fix and run
  the workflow by hand. Signing reads
  `AIRTONE_KEYSTORE`/`AIRTONE_KEYSTORE_PASSWORD`.
- **Store listing: `fastlane/metadata/android/en-US`**, read by F-Droid and
  IzzyOnDroid, copied into Play by hand. `StoreListingTest` draws the images.
  Leave them to the release script, not each UI change, as every version stays
  in git.
- Run `just check` before code commits. Use `just e2e-all` for streaming or
  lifecycle changes. Run `just release-check` before releases.
  `just e2e-watch` keeps the
  playback environment warm while developing.
- **Run connected Gradle tests on the phone.** The API 36
  emulator lacks `ACCESS_LOCAL_NETWORK`. Set `ANDROID_SERIAL`.
  The separate playback scenario uses API 37. See `tools/e2e/README.md` for
  the isolated emulator setup and the same scenario on physical speakers.

### `play` and `foss`

`foss` has two features Play policy rules out:
- a global volume-key filter (`AccessibilityService`, `com.airtone.volumekeys`);
- skipping the capture consent dialog via the `PROJECT_MEDIA` app op, set
  through adb or Shizuku (`ConsentShortcut`).

**`play` must not contain that code at all**, not merely leave it unreachable.
Each has a stub in `src/play`, and `isSupported` is a per-flavour `const`.
Nothing outside `com.airtone.volumekeys` may reference the accessibility
service type. `:app:checkPlayReleasePolicy` (run by `releaseChecks`) checks
the `playRelease` bundle for all `foss`-only symbols and links. Check with
`dexdump` on the APK too if needed.

`foss` also links to GitHub Sponsors (`SupportRow`). Play's payment rules keep
that out of `play` too.

The Shizuku grant shells out to `cmd appops` through a `UserService`. Don't
call `IAppOpsService` over binder: its transaction codes drift between
releases.

## Testing on the phone

- **Wireless adb:** `export ANDROID_SERIAL=$(just wifi <serial>)`.
  The TLS port changes whenever adbd restarts.
- **Grant local network access first** (Android 17). The examples below use
  the standard build. Substitute the local package on the phone. Without permission, discovery
  still works but every LAN socket fails, which looks like a network fault:
  `adb shell pm grant com.airtone android.permission.ACCESS_LOCAL_NETWORK`.
- **No capture-consent dialog means the `PROJECT_MEDIA` op is set.** Reset it
  with `adb shell cmd appops set com.airtone PROJECT_MEDIA default`.
- **A VPN that routes the LAN** (Tailscale subnet router, exit node) breaks
  streaming but not discovery, and the app can't route around it. `VpnRoute`
  detects it; the fix is excluding AirTone from the VPN.
- **Drive the UI with `just ui`**, which works through the accessibility
  tree. Prefer `testTag`s (they surface as `resource-id`). Tags don't reach
  inside a `Dialog` or sheet; match its buttons by label there.
- **`cmd statusbar set-tiles` replaces the whole Quick Settings shade** and
  can't be undone. On a phone someone uses, use `add-tile`/`remove-tile`.
- **Try the older Android speaker search on a new phone:** on a debug build,
  `adb shell run-as com.airtone touch files/force_own_lookup`, then
  restart the app. `MdnsRaopDiscoveryLiveTest` compares it with the platform's
  on the real network: `./gradlew :core:discovery:connectedDebugAndroidTest`.
- **Look at the UI without deploying:** `ScreenSamples.kt` (debug source set)
  renders in Android Studio's preview, or run
  `just screenshots`.

**`RaopSessionTest` drives a real `RaopSession` against `FakeRaopReceiver`
on loopback**: handshake, priming, resends, link failure and a group join, in
`./gradlew test`. Extend it before reaching for hardware.

**`SpeakerGroupTest` plays a whole group to fake receivers**: several
speakers in step, one failing or hanging up while the rest play on,
reconnecting, giving up after the window, moving, and volume. The fake lives
in `core/protocol/src/testShared`, shared by both modules' tests.

**`ShairportSyncInteropTest` checks a real decoder plays the tone**: AirPlay 1
to shairport-sync in Docker, host networking, avahi held to loopback. Opt-in:
`AIRTONE_SHAIRPORT=1`. Passing it says nothing about stricter receivers.

**`LiveReceiverTest` streams to a real receiver from the desktop**, for trying
protocol changes without the phone. It is skipped unless
`AIRTONE_LIVE_RECEIVER` is set; its KDoc lists the other variables. A
default-deny inbound firewall drops the receiver's clock queries and SETUP
then never answers, so allow inbound UDP from the receiver.

```bash
AIRTONE_LIVE_RECEIVER=<ip> ./gradlew :core:protocol:test --tests '*LiveReceiverTest' --rerun
```

`tools/diagnostics/raop_probe.py` is a fake receiver that requests retransmissions. Its UDP
ports must be open in the host firewall, or every audio packet is silently
dropped.

## Design rules that are easy to break

- **One frame counter for the whole group**, owned by `SinkGroup`. It starts
  before any speaker and runs with none attached, so every speaker joins the
  same way, the first included: it primes to the group's timestamp instead of
  starting its own. The group shares one buffer depth, rounded down to whole
  packets (`RtpClock.alignDown`), and one sample rate, the first speaker's.
- **Each speaker's lifecycle is one coroutine** in `SpeakerGroup`: connect,
  play until the link is lost, reconnect within the window, or fail. All
  speaker state is touched on one thread; blocking calls run on `IO`.
  Removing a speaker cancels its coroutine, which closes whatever it holds.
  `SpeakerHandoff` waits for that cleanup even across groups so an old Stop
  cannot silence a new session on the same speaker.
  Each session gets its own "link lost" signal, so a late report from a
  replaced session can't touch the new one. Don't reintroduce flags or epoch
  counters for this.
- **The controller is the only writer of volume.** Sliders, the group slider
  and the volume keys all set levels there; each playing speaker follows its
  level (`SpeakerGroup.applyVolumes`). `StreamingController.groupLevel` is the
  single calculation of the group mean (counting untouched speakers at
  `AirPlayVolume.DEFAULT_LEVEL`), shared by the list, the group slider and the
  media session.
- **Volume is remembered per speaker, never read from it.** The session writes
  the stored level at handshake. The one default is
  `AirPlayVolume.DEFAULT_LEVEL`, resolved only in `StreamingController`
  (`levelFor`, `levelOf`). RAOP refuses volume queries before a
  session exists, so reading isn't possible anyway.
- When a merged speaker has no saved setting under its own id, use its DLNA
  UDN as a fallback for levels, nicknames, protocol and offset. Write to the
  selected id. Never match stored preferences by IP.
- **Changing the capture source reuses the projection:** a new `AudioRecord`
  is swapped in, since a new projection would need consent again.
- **Android's "share one app" consent option doesn't scope the audio.** Only
  AirTone's own picker does, by uid. Don't disable that option in the system
  dialog.
- The app supplies the native ALAC encoder to the JVM AirPlay library.
- **AirPlay streams ALAC only.** Apple's senders send nothing else, so every
  receiver decodes it, while an advertised PCM can't be trusted: a Sonos One
  completes the L16 handshake and plays silence. A receiver without ALAC is
  refused (`Capabilities.offersAlac`). DLNA's WAV is the only PCM.
- **RSA (`et=1`):** no known speaker needs it, so after touching the AirPlay 1
  send path run `ShairportSyncInteropTest`.
- **Link failures:** a failed send, or two keep-alives in a row without a
  reply, reconnects (`RaopSession.watchLink`). One miss is routine on Wi-Fi.
  Don't add tolerance for a receiver whose control channel stays dead while
  audio flows: that was a speaker sharing an access point with the phone,
  fixed on the network, and staying connected left its volume dead.
- **A hang-up is not a link failure.** A receiver closing the connection, or a
  DLNA renderer that stops fetching but still answers, ends that speaker as
  `ReceiverHungUpException`, and so does a 453 while reconnecting. That is how
  shairport-sync and a Sonos One drop a sender another device takes over
  (`ShairportSyncInteropTest`); reconnecting took the speaker straight back.
  A speaker that loses power goes silent instead, so it still reconnects.
- **Never shut down a dispatcher a coroutine may still resume on.**
  `NsdRaopDiscovery` once ran its state on an executor that it shut down with
  `DiscardPolicy`. A probe still connecting when discovery stopped had its
  resumption silently dropped. The flow never completed, so `shareIn` never
  restarted it. AirPlay discovery then stayed dead until the app restarted,
  while DLNA kept working. It now uses `limitedParallelism(1)`, which is never
  shut down. `NsdRaopDiscoveryTest.startsAgainAfterStoppingMidProbe` covers it.

## Conventions

- **Audio threads** (capture, encode, send) are plain threads, never
  coroutines, and must not allocate in steady state. Coroutines and `Flow` are
  for the control plane and UI.
- **Never log per packet.** Log per session, per state change, or on the 30 s
  `HEALTH` line.
- **Keep protocol code in pure-JVM modules**, so it is testable without a
  device.
- **Version checks stay inside a small function beside their feature**, as a
  direct `SDK_INT` check, which is what lint recognises. Callers never see a
  version. The floor is Android 10: playback capture doesn't exist below it.
- **Stock Material 3 components, drawn by the theme.** Each `AppTheme` is a
  `Look` (`ui/theme/Looks.kt`): a full scheme, plus how the speaker cards,
  sliders, switches and chips draw. `LooksTest` checks their contrast. The
  speaker list is one composable (`ui/speakers/SpeakerList`) shared by the
  main screen and the Quick Settings panel.
- **UI text says what happened and what the user can do, in as few words as
  possible.** Not why the app behaves as it does, and not what it does
  inside: "Wrong password", not "the speaker refused it, so it was forgotten".
  The exception is where Android forces something that looks odd: say why in
  a line, e.g. the microphone permission is how Android grants capturing app
  audio, and the screen-sharing prompt never means AirTone sees the screen.
- **Diagnostics sit behind Detailed mode** (`showTechnicalDetails`). The app is
  for people who just want their audio on a speaker.
- **Battery:** with each change, look for an approach that uses less battery
  and take it when it's cheap. It isn't a hard requirement.
- **Comments say why, briefly, and only when the code can't.** Typically a
  measurement or a platform fact someone would otherwise re-debug. None in UI
  code unless it is genuinely surprising. Read a comment before changing what
  it guards; most cite a measurement.
- **No DI framework.** Manual constructor injection.
- **Keep these true as the app changes:**
  - `PRIVACY.md` is the privacy policy Play links to, copied into the app at
    build. A new permission, new stored data, or anything sent off the LAN
    means editing it.
  - Settings → Libraries used is a hand-kept list in `LicencesScreen.kt`, with
    the texts in `res/raw`. Add an entry for a dependency from a new project or
    for a new submodule.
