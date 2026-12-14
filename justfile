set positional-arguments
set quiet

# Respect an explicit JDK. Otherwise use Android Studio on Linux when available.
jbr := "/opt/android-studio/jbr"
export JAVA_HOME := env("JAVA_HOME", if path_exists(jbr) == "true" { jbr } else { "" })
sdk := `sed -n 's/^sdk.dir=//p' local.properties 2>/dev/null || true`
export ANDROID_HOME := env("ANDROID_HOME", if sdk != "" { sdk } else { home_directory() / "Android/Sdk" })
export PATH := ANDROID_HOME / "platform-tools" + ":" + env("PATH")

[private]
default:
    just --list --unsorted

[private]
_build type:
    ./gradlew -q -PsideBySide :app:assemblePlay{{capitalize(type)}} :app:assembleFoss{{capitalize(type)}}

[private]
_install type: (_build type)
    adb install -r -t app/build/outputs/apk/play/{{type}}/app-play-{{type}}.apk
    adb install -r -t app/build/outputs/apk/foss/{{type}}/app-foss-{{type}}.apk

# Build both local APKs without debugging or R8
build: (_build "fast")

# Install both local apps side by side with simulated Play purchases
install: (_install "fast")

# Install both local apps with debugging enabled
install-debug: (_install "debug")

# Install both local apps with full R8 optimisation and simulated Play purchases
install-release: (_install "optimized")

# Run JVM tests
test:
    ./gradlew test

# Run core playback or named Android scenarios on an isolated emulator
e2e *args:
    tools/e2e/emulator.sh "$@"

# Run the AirPlay scenarios on three emulators
e2e-all:
    tools/e2e/emulator.sh --all

# Check Play on Android 10, two DLNA speakers, then AirPlay with DLNA
e2e-matrix:
    just fresh
    AVD=airtone-29 FLAVOR=play tools/e2e/emulator.sh playback
    tools/e2e/emulator.sh --mode dlna playback
    tools/e2e/emulator.sh --mode mixed playback calibration

# Fresh Play install on Android 17, including permissions and single-app consent
fresh:
    FLAVOR=play tools/e2e/emulator.sh freshInstall

# Monitor a continuous two-speaker stream for an hour or a chosen number of seconds
soak seconds="3600":
    tools/e2e/emulator.sh --soak "$1"

# Keep the emulator and receivers ready between edits
e2e-watch:
    tools/e2e/emulator.sh --watch

# Install on ANDROID_SERIAL and check playback on two real speakers by ear
e2e-phone first second *options:
    : "${ANDROID_SERIAL:?Set ANDROID_SERIAL to select the phone}"
    ./gradlew -q -PsideBySide :app:assembleFossDebug :app:assembleFossDebugAndroidTest :tools:e2e:music:assembleLowDebug
    adb install -r app/build/outputs/apk/foss/debug/app-foss-debug.apk
    adb install -r -t app/build/outputs/apk/androidTest/foss/debug/app-foss-debug-androidTest.apk
    adb install -r tools/e2e/music/build/outputs/apk/low/debug/music-low-debug.apk
    python3 tools/e2e/playback.py --serial "$ANDROID_SERIAL" --package com.airtone.foss --speakers "$@"

# Run JVM tests and core playback before committing
check: test e2e

# Run release builds, lint, policy checks, JVM tests and all playback scenarios
release-check:
    AIRTONE_SHAIRPORT=1 ./gradlew releaseChecks
    tools/e2e/emulator.sh --all
    just e2e-matrix

# Prepare X.Y.Z and ask before committing and pushing the release
release version:
    tools/release.sh "$1"

# Connect over Wi-Fi and print the adb target
wifi serial="":
    tools/adb_wifi.sh "$1"

# Follow AirTone logs on the selected device
logs:
    adb logcat -s AirTone:V

# Inspect or drive the selected device through its accessibility tree
ui *args:
    tools/ui.py "$@"

# Render the screen previews and contact sheet without touching store images
screenshots:
    ./gradlew -q :app:testFossDebugUnitTest --tests '*ScreenRenderTest' -Proborazzi.test.record=true --rerun
    tools/screenshots/contact_sheet.py
