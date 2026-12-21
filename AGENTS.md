# AirTone

AirTone streams Android playback audio to AirPlay 1, AirPlay 2 and DLNA speakers
on the same network. See [Contributing](CONTRIBUTING.md) for the module map,
development setup and testing conventions.

## Checks

- Start bug fixes with a test that reproduces the failure. Exercise real
  components and fake only external systems.
- Run `just check` before code commits. Add `just e2e-all` for streaming or
  lifecycle changes. Use `just e2e-matrix` to check DLNA and mixed playback.
- After AirPlay 1 sender changes, run the [Shairport Sync test](tools/e2e/README.md#receiver-tests).
- Run `just release-check` before releases. Use [the release script](tools/release.sh)
  through `just release X.Y.Z` to prepare a release.
- Keep the same numbered phone screenshots across stores. Only the feature
  graphic is regenerated at release time.

## Build variants

- Keep the volume-key accessibility service, Shizuku, the capture consent
  shortcut and GitHub Sponsors links in `app/src/foss`. Use stubs in `app/src/play`.
  Exclude FOSS-only code from Play even if unreachable. Verify the bundle with
  `:app:checkPlayReleasePolicy`.
- Only `com.airtone.volumekeys` may reference the accessibility service type.
  Use `cmd appops` through Shizuku. Binder transaction codes vary by Android version.
- Play releases always use `app/src/googlePlay` billing. The checkout simulator in
  `app/src/simulator` uses a separate app ID. See [local builds](README.md#building-from-source).

## Streaming

- Keep protocol code in pure JVM modules. Check network conditions before
  changing a protocol. Avoid receiver-specific behaviour.
- Use ALAC for both AirPlay versions, even when a receiver advertises PCM.
  Some receivers accept PCM but play silence. DLNA serves live WAV over HTTP.
- Keep capture, encoding and sending on dedicated threads. Allocate nothing
  in steady state. Log session changes and periodic health, never individual packets.
- [SinkGroup](core/audio/src/main/kotlin/com/airtone/audio/SinkGroup.kt) owns
  one clock, sample rate and buffer depth for the group. Advance the clock even
  with no speakers. Prime every speaker to it, including the first.
- Follow the lifecycle in [SpeakerGroup](app/src/main/kotlin/com/airtone/streaming/SpeakerGroup.kt).
  Use one coroutine per speaker and one link-loss signal per session.
  Wait for `SpeakerHandoff` so an old Stop cannot silence a new session.
- Reconnect on a failed send or two consecutive missed AirPlay keep-alives.
  Release a speaker that hangs up or reports busy
  during reconnect. Another sender may have taken over.
- Keep the discovery dispatcher alive for late callbacks. Stopping discovery
  mid-probe must leave it able to restart.
- Reuse the current `MediaProjection` when switching sources. Replace only
  `AudioRecord`. AirTone selects audio by app UID independently of Android's
  screen-sharing choice.

## Volume and settings

- Route all volume changes through `StreamingController`. Use `groupLevel` for
  the group mean and `AirPlayVolume.DEFAULT_LEVEL` for untouched speakers.
  Send the remembered level during connection. Never query the receiver for it.
- Read preferences by speaker ID. For merged speakers, fall back to the DLNA
  UDN for volume, nickname, protocol and sync offset. Write to the selected ID.
  Never identify a speaker by its IP address.

## Android and UI

- Keep `SDK_INT` checks next to the feature so lint can verify them. Use
  constructor injection and prefer the lower-power option when practical.
- Use Material 3 and the existing `Look` theme system. Keep `SpeakerList` shared
  between the main screen and Quick Settings. Check theme contrast with `LooksTest`.
- Say what happened and what the user can do. Explain surprising Android
  permission prompts in plain language. Keep diagnostics behind Detailed mode.

## Keeping documentation current

- Update [the privacy policy](PRIVACY.md) for new permissions, stored data
  or data sent outside the local network. The app bundles this file.
- For a new third-party project or submodule, update `LicencesScreen.kt`
  and include the licence in `app/src/main/res/raw`.
