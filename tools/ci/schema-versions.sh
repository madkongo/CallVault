#!/usr/bin/env bash
# Prints the two database schema versions of a source tree, old or new (G17-C, N2-047, design W3-G17 §5.3):
#   recordings.db=<n> transcripts.db=<m>
# Reads the @Database(... version = N ...) literal (2.5.1's form) or the constant it names (`const val NAME = N`, 2.5.2's form).
# Usage: schema-versions.sh <tree>. Exit 2 and "unknown" when either cannot be read: UNKNOWN blocks, and a person looks.
set -uo pipefail
tree="${1:-}"
[ -n "$tree" ] && [ -d "$tree" ] || { echo "unknown (no tree: '$tree')"; exit 2; }

# version <file>: the schema version of the @Database class in <file>, or nothing.
version() {
  local file="$1"
  [ -f "$file" ] || return 0
  # The annotation's arguments: from "@Database(" up to the class declaration.
  local args; args="$(awk '/@Database\(/{on=1} on{print} on && /abstract class/{exit}' "$file" | tr '\n' ' ')"
  local expr; expr="$(printf '%s' "$args" | sed -n 's/.*[^A-Za-z_]version[[:space:]]*=[[:space:]]*\([A-Za-z0-9_.]*\).*/\1/p')"
  [ -n "$expr" ] || return 0
  case "$expr" in
    *[!0-9]*) local name="${expr##*.}"
              sed -n "s/.*const[[:space:]][[:space:]]*val[[:space:]][[:space:]]*${name}[[:space:]]*=[[:space:]]*\([0-9][0-9]*\).*/\1/p" "$file" | head -1 ;;
    *)        printf '%s\n' "$expr" ;;
  esac
}

base="$tree/app/src/main/java/com/baba/callvault/data"
r="$(version "$base/recordings/db/RecordingDatabase.kt")"
t="$(version "$base/transcripts/db/TranscriptDatabase.kt")"
if [ -z "$r" ] || [ -z "$t" ]; then
  echo "unknown (recordings.db=${r:-?} transcripts.db=${t:-?})"
  exit 2
fi
echo "recordings.db=$r transcripts.db=$t"
