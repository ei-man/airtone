#!/usr/bin/env bash
# Release a version: runs the tests, lint and builds, sets appVersion, redraws the
# store images, commits both and pushes to main, which starts
# .github/workflows/release.yml.
#
# Write fastlane/metadata/android/en-US/changelogs/<versionCode>.txt first; this
# stops and names the file if it's missing. Asks before committing, so the images
# can be looked at. Everything else must already be committed, as the images are
# drawn from the working tree and the workflow checks them against the commit.
#
#   ./tools/release.sh 1.2.3
set -euo pipefail

die() { echo "release: $*" >&2; exit 1; }

cd "$(git rev-parse --show-toplevel)"

version=${1:-}
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "usage: tools/release.sh X.Y.Z"

# The same sum as versionCode in app/build.gradle.kts.
code_of() { IFS=. read -r major minor patch <<<"$1"; echo $((major * 10000 + minor * 100 + patch)); }
code=$(code_of "$version")
current=$(sed -n 's/^appVersion=//p' gradle.properties)
((code > $(code_of "$current"))) || die "$version isn't newer than $current"

changelog=fastlane/metadata/android/en-US/changelogs/$code.txt
[[ -s $changelog ]] || die "write $changelog first"

[[ $(git branch --show-current) == main ]] || die "not on main"
[[ -z $(git status --porcelain -- . ":!$changelog") ]] || die "commit everything else first"
git fetch -q origin main
[[ $(git rev-parse HEAD) == $(git rev-parse origin/main) ]] || die "main differs from origin/main"

./gradlew -q releaseChecks

sed -i "s/^appVersion=.*/appVersion=$version/" gradle.properties
# --rerun: a cached result would draw nothing.
./gradlew -q :app:testFossDebugUnitTest --tests '*StoreListingTest' -Proborazzi.test.record=true --rerun

git status --short
read -rp "Release $version? This commits and pushes. [y/N] " answer
if [[ $answer != y ]]; then
    git restore gradle.properties fastlane/metadata/android/en-US/images
    die "stopped, version and images put back"
fi

git add gradle.properties fastlane
git commit -q -m "release $version"
git push -q -u origin main
echo "Pushed. Follow the release with: gh run watch"
