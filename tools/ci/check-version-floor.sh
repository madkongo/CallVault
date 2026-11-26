#!/usr/bin/env bash
# Version-code gates (N2-120, M2). Android refuses a lower versionCode over a higher one, and uninstalling to get around it
# wipes the ADB pairing, so a build below what is installed is uninstallable.
#
#   check-version-floor.sh                  the default versionCode in app/build.gradle.kts is at or above the last release
#                                           (tools/ci/versioncode-last-release.txt), and the ledger file is not stale.
#   check-version-floor.sh --release-code N a release build with code N is at or above the highest code ever built
#                                           (tools/ci/versioncode-highest-issued.txt). app/build.gradle.kts applies the same
#                                           rule to every assemble/bundle/package release task.
#
# How the two files move (docs/dev-notes/release-version-codes.md):
#   * The release bump raises ONLY the default code in app/build.gradle.kts, to a code above everything built so far.
#   * After the release is PUBLISHED, both files are raised to the published code.
#   * highest-issued also follows test builds (the BabApps build ledger), so it can sit above the last release.
#   * Rebuilding a release candidate at the same code must pass, so the release rule is "at or above", never "strictly above".
# CV_ROOT points the script at another tree (tools/ci/test-check-version-floor.sh uses it).
set -euo pipefail
root="${CV_ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}"
last="$(tr -d '[:space:]' < "$root/tools/ci/versioncode-last-release.txt")"
issued="$(tr -d '[:space:]' < "$root/tools/ci/versioncode-highest-issued.txt")"
case "$last$issued" in
  *[!0-9]*|"") echo "check-version-floor: the floor files must hold plain numbers (last-release='$last', highest-issued='$issued')" >&2; exit 2 ;;
esac
if [ "$issued" -lt "$last" ]; then
  echo "check-version-floor: highest-issued $issued is below last-release $last; the ledger file is stale" >&2
  exit 1
fi
if [ "${1:-}" = "--release-code" ]; then
  code="${2:?--release-code needs a number}"
  case "$code" in *[!0-9]*|"") echo "check-version-floor: --release-code must be a number, got '$code'" >&2; exit 2 ;; esac
  if [ "$code" -lt "$issued" ]; then
    echo "check-version-floor: release code $code is below the highest code ever built ($issued); raise the default in app/build.gradle.kts" >&2
    exit 1
  fi
  echo "check-version-floor: release code $code >= highest built $issued"
  exit 0
fi
code="$(sed -n 's/.*val ciVersionCode = .*orElse(\([0-9][0-9]*\)).*/\1/p; /^}\.orElse(\([0-9][0-9]*\))$/s//\1/p' "$root/app/build.gradle.kts" | tail -n 1)"
if [ -z "$code" ]; then
  echo "check-version-floor: could not read the default versionCode from app/build.gradle.kts" >&2
  exit 2
fi
if [ "$code" -lt "$last" ]; then
  echo "check-version-floor: versionCode $code is below the last release $last; this build could not install over a release" >&2
  exit 1
fi
echo "check-version-floor: versionCode $code >= last release $last (highest ever built: $issued)"
