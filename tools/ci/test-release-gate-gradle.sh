#!/usr/bin/env bash
# The real Gradle release gate (app/build.gradle.kts), not the shell copy of its rule: `assembleRelease --dry-run` configures the
# project, which is where the gate throws, and builds nothing. Reads the ledger file as it is, so the cases are written from it.
set -uo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
read -r code name < "$root/tools/ci/versioncode-highest-issued.txt"
fail=0
try() { # <name> <code> <versionName> <want: pass|fail>
  (cd "$root" && ./gradlew -q :app:assembleRelease --dry-run "-PversionCode=$2" "-PversionName=$3" >/dev/null 2>&1)
  local rc=$? want=0; [ "$4" = fail ] && want=1
  if { [ "$want" -eq 0 ] && [ "$rc" -ne 0 ]; } || { [ "$want" -eq 1 ] && [ "$rc" -eq 0 ]; }; then echo "FAIL $1 (exit $rc)"; fail=1; else echo "ok   $1"; fi
}
try "a code above the highest built passes"            "$((code + 1))" "9.9.9"  pass
try "equal code, the same versionName passes"          "$code"         "$name"  pass
try "equal code, a different versionName fails"        "$code"         "9.9.9"  fail
try "a code below the highest built fails"             "$((code - 1))" "9.9.9"  fail
exit $fail
