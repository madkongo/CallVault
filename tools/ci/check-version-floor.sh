#!/usr/bin/env bash
# Fails when the default versionCode in app/build.gradle.kts is below the last shipped release
# (tools/ci/versioncode-last-release.txt). Android refuses a lower versionCode over a higher one,
# and uninstalling to get around it wipes the ADB pairing, so a build below that is uninstallable.
#
# Two files, two meanings (N2-120):
#   versioncode-last-release.txt    the code of the last PUBLISHED release. The default must be at or above it.
#   versioncode-highest-issued.txt  the highest code ever BUILT for any phone (BabApps build ledger). Any release
#                                   build must use a code strictly above it; app/build.gradle.kts enforces that.
# Raise both in the same commit as every release version bump.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
last="$(tr -d '[:space:]' < "$root/tools/ci/versioncode-last-release.txt")"
issued="$(tr -d '[:space:]' < "$root/tools/ci/versioncode-highest-issued.txt")"
code="$(sed -n 's/.*val ciVersionCode = .*orElse(\([0-9][0-9]*\)).*/\1/p; /^}\.orElse(\([0-9][0-9]*\))$/s//\1/p' "$root/app/build.gradle.kts" | tail -n 1)"
if [ -z "$code" ]; then
  echo "check-version-floor: could not read the default versionCode from app/build.gradle.kts" >&2
  exit 2
fi
case "$last$issued" in
  *[!0-9]*|"") echo "check-version-floor: the floor files must hold plain numbers (last-release='$last', highest-issued='$issued')" >&2; exit 2 ;;
esac
if [ "$code" -lt "$last" ]; then
  echo "check-version-floor: versionCode $code is below the last release $last; this build could not install over a release" >&2
  exit 1
fi
if [ "$issued" -lt "$last" ]; then
  echo "check-version-floor: highest-issued $issued is below last-release $last; the ledger file is stale" >&2
  exit 1
fi
echo "check-version-floor: versionCode $code >= last release $last (highest ever built: $issued)"
