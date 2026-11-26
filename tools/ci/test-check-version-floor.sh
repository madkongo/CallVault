#!/usr/bin/env bash
# Cases for tools/ci/check-version-floor.sh (BabApps #444, M2): the release gate must not deadlock the release process.
# Runs the script against throw-away copies of the two floor files. No Gradle.
set -uo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
script="$here/check-version-floor.sh"
fail=0
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/tools/ci" "$tmp/app"

# case <name> <last-release> <highest-issued "code name"> <default code> <release "code name" or -> <expected exit>
run() {
  local name="$1" last="$2" issued="$3" default="$4" release="$5" want="$6"
  echo "$last" > "$tmp/tools/ci/versioncode-last-release.txt"
  echo "$issued" > "$tmp/tools/ci/versioncode-highest-issued.txt"
  printf 'val ciVersionCode = providers.gradleProperty("versionCode").map { it }.orElse(%s)\n' "$default" > "$tmp/app/build.gradle.kts"
  local args=()
  if [ "$release" != "-" ]; then args=(--release-code "${release%% *}" --release-name "${release#* }"); fi
  CV_ROOT="$tmp" "$script" ${args[@]+"${args[@]}"} >/dev/null 2>&1
  local got=$?
  if [ "$got" -ne "$want" ]; then echo "FAIL $name: exit $got, wanted $want"; fail=1; else echo "ok   $name"; fi
}

run "default at the last release passes"                         20610 "20722 2.5.2-w0-dbg" 20610 -                  0
run "default below the last release fails"                       20610 "20722 2.5.2-w0-dbg" 20600 -                  1
run "release bump: a code above everything built passes"         20610 "20722 2.5.2-w0-dbg" 20723 "20723 2.5.2"      0
run "RC rebuilt: equal code, same versionName passes"            20723 "20723 2.5.2-rc1"    20723 "20723 2.5.2-rc1"  0
run "equal code, different versionName fails"                    20610 "20722 2.5.2-w0-dbg" 20722 "20722 2.5.2"      1
run "equal code, same versionName passes"                        20610 "20722 2.5.2-w0-dbg" 20722 "20722 2.5.2-w0-dbg" 0
run "RC rebuilt after a test build raised the ledger fails"      20610 "20730 2.5.2-w0-dbg" 20723 "20723 2.5.2-rc1"  1
run "release code below the highest built fails"                 20610 "20722 2.5.2-w0-dbg" 20610 "20610 2.5.2"      1
run "ledger below the last release is a stale file"              20610 "20500 2.5.1"        20610 -                  1
run "ledger line without a versionName is refused"               20610 "20722"              20610 -                  2
exit $fail
