#!/usr/bin/env bash
# Cases for tools/ci/schema-versions.sh and tools/ci/check-schema-handout.sh (G17-C, N2-047, design W3-G17 §5.3).
# The rule: a build whose schema is lower than a build already put on a phone at a LOWER OR EQUAL versionCode must never be put on a
# phone (Android accepts the same code with install -r; a lower code only with -d, which is never used). Throw-away trees; no Gradle.
set -uo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
versions="$here/schema-versions.sh"
check="$here/check-schema-handout.sh"
fail=0
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
rdir="app/src/main/java/com/baba/callvault/data/recordings/db"
tdir="app/src/main/java/com/baba/callvault/data/transcripts/db"

# tree <name> <recordings form: "lit N" | "const N" | "garbage"> <transcripts form: same>
tree() {
  local root="$tmp/$1"; mkdir -p "$root/$rdir" "$root/$tdir"
  write "$root/$rdir/RecordingDatabase.kt" RecordingDatabase "$2"
  write "$root/$tdir/TranscriptDatabase.kt" TranscriptDatabase "$3"
  echo "$root"
}
write() {
  local file="$1" cls="$2" form="$3" n="${3#* }"
  case "$form" in
    lit*)   printf '@Database(entities = [A::class, B::class], version = %s, exportSchema = false)\nabstract class %s : RoomDatabase() {\n}\n' "$n" "$cls" > "$file" ;;
    multi*) printf '@Database(\n    entities = [\n        A::class\n    ],\n    version = %s,\n    exportSchema = true\n)\nabstract class %s : RoomDatabase() {\n}\n' "$n" "$cls" > "$file" ;;
    const*) printf '@Database(entities = [A::class], version = %s.SCHEMA_VERSION, exportSchema = true)\nabstract class %s : RoomDatabase() {\n    companion object {\n        const val SCHEMA_VERSION = %s\n    }\n}\n' "$cls" "$cls" "$n" > "$file" ;;
    *)      printf 'abstract class %s : RoomDatabase()\n' "$cls" > "$file" ;;
  esac
}
expect() { # <name> <wanted exit> <wanted stdout or -> <command...>
  local name="$1" want="$2" out="$3"; shift 3
  local got_out; got_out="$("$@" 2>/dev/null)"; local got=$?
  if [ "$got" -ne "$want" ]; then echo "FAIL $name: exit $got, wanted $want"; fail=1; return; fi
  if [ "$out" != "-" ] && [ "$got_out" != "$out" ]; then echo "FAIL $name: printed '$got_out', wanted '$out'"; fail=1; return; fi
  echo "ok   $name"
}

main_form="$(tree main "lit 3" "multi 9")"
const_form="$(tree const "const 9" "const 15")"
broken="$(tree broken "garbage" "const 15")"
expect "main's literal form is read"            0 "recordings.db=3 transcripts.db=9"  "$versions" "$main_form"
expect "the constant form is read"              0 "recordings.db=9 transcripts.db=15" "$versions" "$const_form"
expect "an unreadable file is unknown (2)"      2 -                                    "$versions" "$broken"
expect "a missing tree is unknown (2)"          2 -                                    "$versions" "$tmp/nowhere"

ledger="$tmp/SCHEMA-LEDGER.txt"
cat > "$ledger" <<'L'
# code name recordings.db=N transcripts.db=M
20722 2.5.2-w0-dbg recordings.db=9 transcripts.db=15
20730 2.5.2-g16-dbg recordings.db=10 transcripts.db=15
L
older="$(tree older "const 9" "const 15")"
newest="$(tree newest "const 10" "const 16")"
lowt="$(tree lowt "const 10" "const 14")"
expect "equal schema at a higher code passes"            0 - "$check" 20740 "$newest" "$ledger"
expect "a lower-schema build at a higher code fails"     1 - "$check" 20740 "$older" "$ledger"
expect "a lower transcripts schema alone fails"          1 - "$check" 20740 "$lowt" "$ledger"
expect "a lower-code lower-schema build passes"          0 - "$check" 20725 "$older" "$ledger"
expect "the SAME code with a lower schema fails (r2 L1)" 1 - "$check" 20730 "$older" "$ledger"
expect "the same code with the same schema passes"       0 - "$check" 20730 "$newest" "$ledger"
expect "an unreadable tree blocks (2)"                   2 - "$check" 20740 "$broken" "$ledger"
expect "a missing ledger blocks (2)"                     2 - "$check" 20740 "$newest" "$tmp/no-ledger.txt"
printf '20735 bad-line recordings.db=x\n' >> "$ledger"
expect "a malformed ledger line blocks (2)"              2 - "$check" 20740 "$newest" "$ledger"
exit $fail
