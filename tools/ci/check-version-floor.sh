#!/usr/bin/env bash
# Version-code gates (N2-120, M2). Android refuses a lower versionCode over a higher one, and uninstalling to get around it
# wipes the ADB pairing, so a build below what is installed is uninstallable.
#
#   check-version-floor.sh                  the default versionCode in app/build.gradle.kts is at or above the last release
#                                           (tools/ci/versioncode-last-release.txt), and the ledger file is not stale.
#   check-version-floor.sh --release-code N --release-name V
#                                           a release build with code N and versionName V does not reuse a code. The ledger file
#                                           tools/ci/versioncode-highest-issued.txt holds "<code> <versionName>" of the highest code
#                                           ever built. N above it passes; N equal to it passes only with the same versionName (a real
#                                           rebuild of that release candidate); anything else fails. app/build.gradle.kts applies the
#                                           same rule to every assemble/bundle/package release task.
#
# How the two files move (docs/dev-notes/release-version-codes.md):
#   * The release bump raises ONLY the default code in app/build.gradle.kts, to a code above everything built so far.
#   * After the release is PUBLISHED, both files are raised to the published code.
#   * highest-issued also follows test builds (the BabApps build ledger), so it can sit above the last release.
#   * Rebuilding a release candidate at the same code and the same versionName must pass; the same code with another versionName is
#     a different APK on a used code and must not.
# CV_ROOT points the script at another tree (tools/ci/test-check-version-floor.sh uses it).
set -euo pipefail
root="${CV_ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}"
last="$(tr -d '[:space:]' < "$root/tools/ci/versioncode-last-release.txt")"
issued_line="$(tr -s '[:space:]' ' ' < "$root/tools/ci/versioncode-highest-issued.txt" | sed 's/^ //; s/ $//')"
issued="${issued_line%% *}"
issued_name=""; case "$issued_line" in *" "*) issued_name="${issued_line#* }" ;; esac
case "$last$issued" in
  *[!0-9]*|"") echo "check-version-floor: the floor files must start with plain numbers (last-release='$last', highest-issued='$issued_line')" >&2; exit 2 ;;
esac
if [ -z "$issued_name" ]; then
  echo "check-version-floor: versioncode-highest-issued.txt must read '<code> <versionName>', got '$issued_line'" >&2; exit 2
fi
if [ "$issued" -lt "$last" ]; then
  echo "check-version-floor: highest-issued $issued is below last-release $last; the ledger file is stale" >&2
  exit 1
fi
if [ "${1:-}" = "--release-code" ]; then
  code="${2:?--release-code needs a number}"
  [ "${3:-}" = "--release-name" ] || { echo "check-version-floor: --release-code N needs --release-name V" >&2; exit 2; }
  name="${4:?--release-name needs a versionName}"
  case "$code" in *[!0-9]*|"") echo "check-version-floor: --release-code must be a number, got '$code'" >&2; exit 2 ;; esac
  if [ "$code" -lt "$issued" ] || { [ "$code" -eq "$issued" ] && [ "$name" != "$issued_name" ]; }; then
    echo "check-version-floor: release $code $name reuses or undercuts a built code (highest built: $issued $issued_name); raise the default in app/build.gradle.kts" >&2
    exit 1
  fi
  echo "check-version-floor: release $code $name does not reuse a built code (highest built: $issued $issued_name)"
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
