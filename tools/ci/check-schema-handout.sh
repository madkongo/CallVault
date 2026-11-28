#!/usr/bin/env bash
# The hand-out guard (G17-C, N2-047, design W3-G17 §5.3). Run before ANY build is put on a phone.
# Rule: a build whose schema is lower than any build already put on a phone at a LOWER OR EQUAL versionCode must never be put on a
# phone. Android accepts an install over the SAME code (adb install -r), so "same code, lower schema" is as dangerous as "higher
# code, lower schema": that older code would open a newer database. A lower code is refused by Android only without -d: never use
# `adb install -d` (or -r -d) on a phone that holds data; a debuggable build installed with -d goes down to any code.
# Usage: check-schema-handout.sh <versionCode> <source tree> <ledger>
#   The ledger (one per coordinator, outside the repo) holds one line per build put on a phone:
#     <code> <name> recordings.db=<r> transcripts.db=<t>      (# comments allowed)
# Exit 0: safe. Exit 1: refused (the lines it conflicts with are printed). Exit 2: unknown (unreadable tree or ledger): blocks.
set -uo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
code="${1:-}"; tree="${2:-}"; ledger="${3:-}"
case "$code" in ''|*[!0-9]*) echo "unknown: versionCode '$code' is not a number"; exit 2 ;; esac
[ -n "$ledger" ] && [ -f "$ledger" ] || { echo "unknown: no ledger at '$ledger'"; exit 2; }

mine="$("$here/schema-versions.sh" "$tree")" || { echo "unknown: $mine"; exit 2; }
r="${mine#recordings.db=}"; r="${r%% *}"
t="${mine##*transcripts.db=}"

conflicts=""
lineno=0
while IFS= read -r line || [ -n "$line" ]; do
  lineno=$((lineno + 1))
  case "$line" in ''|'#'*) continue ;; esac
  # shellcheck disable=SC2086
  set -- $line
  lc="${1:-}"; lr="${3#recordings.db=}"; lt="${4#transcripts.db=}"
  case "$lc" in ''|*[!0-9]*) echo "unknown: ledger line $lineno has no code: $line"; exit 2 ;; esac
  case "${3:-}" in recordings.db=*) ;; *) echo "unknown: ledger line $lineno: $line"; exit 2 ;; esac
  case "${4:-}" in transcripts.db=*) ;; *) echo "unknown: ledger line $lineno: $line"; exit 2 ;; esac
  case "$lr" in ''|*[!0-9]*) echo "unknown: ledger line $lineno: $line"; exit 2 ;; esac
  case "$lt" in ''|*[!0-9]*) echo "unknown: ledger line $lineno: $line"; exit 2 ;; esac
  if [ "$lc" -le "$code" ] && { [ "$lr" -gt "$r" ] || [ "$lt" -gt "$t" ]; }; then
    conflicts="$conflicts
  $line"
  fi
done < "$ledger"

if [ -n "$conflicts" ]; then
  echo "REFUSED: build $code ($mine) has an older schema than builds already put on a phone at a lower or equal code:$conflicts"
  echo "A phone holding one of them would open its newer database with this older code. Cut this build from newer source."
  exit 1
fi
echo "ok: build $code ($mine) is not older than any lower- or equal-code build in the ledger"
