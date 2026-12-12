#!/usr/bin/env bash
# Puts Robolectric's Android jars into the local Maven repository before the unit tests run.
#
# Robolectric downloads each SDK's android-all jar the first time a test needs it, in the middle of the test run, with no retry. On
# GitHub's runners one failed download failed every test of that SDK in the fork (19 tests, 2026-12-11, SDK 34). CI keeps these jars
# in its cache; on a cache miss this script fetches them up front, with retries, and checks each against Maven's SHA-512.
#
# Usage: tools/ci/prefetch-robolectric-jars.sh   (REPO overrides the local repository, default ~/.m2/repository)
set -euo pipefail

REPO="${REPO:-$HOME/.m2/repository}"
BASE="https://repo1.maven.org/maven2/org/robolectric/android-all-instrumented"
# The SDKs the tests run on (@Config(sdk = [30, 32, 33, 34, 35])), as Robolectric 4.14 names them. A Robolectric upgrade changes them:
# the test run then downloads the new ones itself and this list only needs refreshing (see ~/.m2/.../android-all-instrumented locally).
VERSIONS=(
  11-robolectric-6757853-i7
  12.1-robolectric-8229987-i7
  13-robolectric-9030017-i7
  14-robolectric-10818077-i7
  15-robolectric-12650502-i7
)

fetch() { # url dest
  curl -fsSL --retry 5 --retry-delay 5 --retry-all-errors --connect-timeout 30 -o "$2" "$1"
}

sha512_of() {
  if command -v sha512sum > /dev/null; then sha512sum "$1" | cut -d' ' -f1; else shasum -a 512 "$1" | cut -d' ' -f1; fi
}

for v in "${VERSIONS[@]}"; do
  dir="$REPO/org/robolectric/android-all-instrumented/$v"
  for ext in jar pom; do
    name="android-all-instrumented-$v.$ext"
    if [[ -s "$dir/$name" && -s "$dir/$name.sha512" ]]; then
      echo "have $name"
      continue
    fi
    mkdir -p "$dir"
    tmp="$(mktemp -d)"
    fetch "$BASE/$v/$name" "$tmp/$name"
    fetch "$BASE/$v/$name.sha512" "$tmp/$name.sha512"
    want="$(tr -d ' \r\n' < "$tmp/$name.sha512" | cut -c1-128)"
    got="$(sha512_of "$tmp/$name")"
    if [[ "$want" != "$got" ]]; then
      echo "SHA-512 mismatch for $name" >&2
      rm -rf "$tmp"
      exit 1
    fi
    mv "$tmp/$name" "$tmp/$name.sha512" "$dir/"
    rm -rf "$tmp"
    echo "fetched $name"
  done
done
