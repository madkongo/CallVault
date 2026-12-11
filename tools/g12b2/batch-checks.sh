#!/bin/bash
# batch-checks.sh <base> <head> [repo-dir]   (BabApps #484, G12-B2)
# The coordinator's gate for a batch: what the batch dropped from its log lines, and what it weakened in the checks.
#   dropped-values.py   reports the values and key= labels of every removed string literal that nothing added in the file carries (never fails).
#   test-weakening.py   reports removed asserts / samples and ceilings that went up (exit 1 when a ceiling or baseline went up).
# Exit status: that of test-weakening.py.
set -u
if [ $# -lt 2 ]; then echo "usage: batch-checks.sh <base> <head> [repo-dir]" >&2; exit 2; fi
here="$(cd "$(dirname "$0")" && pwd)"
base="$1"; head="$2"; repo=()
[ $# -ge 3 ] && repo=(--repo "$3")
echo "== dropped-values $base..$head =="
python3 "$here/dropped-values.py" "$base" "$head" ${repo[@]+"${repo[@]}"} || exit 2
echo "== test-weakening $base..$head =="
python3 "$here/test-weakening.py" "$base" "$head" ${repo[@]+"${repo[@]}"}
status=$?
[ $status -eq 0 ] && echo "batch-checks: ok" || echo "batch-checks: FAILED (a ceiling or baseline went up)"
exit $status
