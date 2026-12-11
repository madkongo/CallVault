#!/bin/bash
# Proves g01-lib.sh's retention check fails when the sweep line is absent or deleted a copy, and passes otherwise (BabApps #484 S2 r2, M2).
#   tools/device-checks/g01-lib-selftest.sh      (no phone needed)
DIR=$(cd "$(dirname "$0")" && pwd); source "$DIR/g01-lib.sh" dummy-serial
expect() { # expect <0|1> "<what>" "<events text>"
  printf '%s\n' "$3" | retention_swept_without_deleting; local got=$?
  if [ "$got" -eq "$1" ]; then pass "$2"; else fail "$2 (exit $got, wanted $1)"; fi
}
expect 0 "sweep ran, nothing deleted" $'x\nretention: sweep ran (deletedLocal=0, deletedByCap=null, ...)'
expect 1 "line absent (the old check passed here)" $'x\ncall: something else'
expect 1 "empty events file" ""
expect 1 "sweep deleted a copy" $'retention: sweep ran (deletedLocal=2, deletedByCap=0, ...)'
expect 1 "one clean sweep, one that deleted" $'retention: sweep ran (deletedLocal=0, x)\nretention: sweep ran (deletedLocal=1, x)'
# The mark: an old sweep from an earlier run (before the mark) must not count.
old=$'retention: sweep ran (deletedLocal=0, deletedByCap=null, old)\n'
mark=$(printf '%s' "$old" | wc -c | tr -d ' ')
after() { printf '%s' "$1" | events_after "$mark" | retention_swept_without_deleting; }
after "$old"; [ $? -ne 0 ] && pass "an old sweep only, before the mark, fails" || fail "an old sweep only, before the mark, passed"
after "$old"$'x\nretention: sweep ran (deletedLocal=0, new)\n'; [ $? -eq 0 ] && pass "a new sweep after the mark passes" || fail "a new sweep after the mark failed"
after "$old"$'retention: sweep ran (deletedLocal=3, new)\n'; [ $? -ne 0 ] && pass "a new sweep that deleted fails" || fail "a new deleting sweep passed"
printf 'short' | events_after 999 >/dev/null; [ $? -ne 0 ] && pass "a file shorter than the mark (rotated) fails" || fail "rotated file passed"
finish
