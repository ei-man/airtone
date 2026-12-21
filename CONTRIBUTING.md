# Contributing to AirTone

If you have a speaker, you can help by [sharing how it works with AirTone](https://github.com/ei-man/airtone/discussions/1).
Include the model, the connection you used and whether it stayed in sync
with other speakers.

For bugs and feature requests, [open an issue](https://github.com/ei-man/airtone/issues/new/choose).
For questions, use [Discussions](https://github.com/ei-man/airtone/discussions).

## Getting started

Follow [Building from source](README.md#building-from-source) to clone the
repository with its native libraries and build your first APK.

Run `just` to list the development commands. Try `just test` for the JVM tests
or `just screenshots` to preview the UI without installing the app.

## Where to make changes

| Directory | What lives there |
| --- | --- |
| [app](app) | Compose UI, settings, streaming service and speaker groups |
| [core/discovery](core/discovery) | Finding speakers with mDNS and SSDP |
| [core/audio](core/audio) | Capturing audio, resampling and keeping speakers in sync |
| [core/protocol](core/protocol) | AirPlay 1 and 2, including RTSP, packet delivery and timing |
| [core/dlna](core/dlna) | DLNA playback, speaker controls and live WAV streaming |
| [core/model](core/model) | Shared types, timing and logging |
| [native](native) | Android bindings for ALAC and libsamplerate |

For example, if a speaker falls out of sync when it rejoins a group, start
with the [speaker lifecycle](app/src/main/kotlin/com/airtone/streaming/SpeakerGroup.kt)
and the [group clock](core/audio/src/main/kotlin/com/airtone/audio/SinkGroup.kt).

## Making changes

- Keep fixes useful across receivers. If only one model fails, check the
  network and capture the protocol exchange before changing shared behaviour.
- Keep refactoring in a separate commit and preserve existing behaviour.
- Explain surprising decisions close to the code, especially when working
  around an Android limitation or a measured playback problem.

## Testing

Start a bug fix with a test that reproduces the problem. Check what a listener
hears or a receiver gets. For example, when a speaker reconnects, verify that
it rejoins in sync while the other speaker keeps playing.

Use real AirTone components. For protocol errors, a fake receiver on loopback
can drop packets or close a connection at the right moment. Avoid mocking
AirTone classes or asserting which methods ran.

1. Run `just check` before committing code. It runs the JVM tests and streams
   audio from an emulator to two virtual speakers.
2. For streaming or lifecycle changes, extend an existing [playback scenario](tools/e2e/README.md)
   where possible and run `just e2e-all`.
3. For DLNA or mixed groups, also run `just e2e-matrix`.

The [playback guide](tools/e2e/README.md) covers Linux setup and testing
with real speakers.

## Pull requests

Describe what changes for the user, link any related issue and say what you
tested. If you couldn't run a check, mention which one. For a visual change,
include a screenshot so reviewers can see the difference.
