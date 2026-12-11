#!/usr/bin/env bash
# Fails when a string's English text changed since <ref> but a locale still has its old translation (N2-096).
#
#   tools/ci/check-stale-translations.sh <ref>
#
# CI runs it against the pull request's merge base (checkout needs fetch-depth: 0); the release checklist runs it
# against the last release tag (for 2.5.2 that is v2.5.1). A key whose English changed on purpose, and whose locale text
# is still right, goes in app/src/main/res/translation-stale-ok.txt as `<values-dir|*> <key> # reason`; that file is emptied
# at every release.
set -euo pipefail
ref="${1:?usage: check-stale-translations.sh <git ref>}"
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$root"
git rev-parse --verify --quiet "$ref^{commit}" >/dev/null || { echo "check-stale-translations: unknown ref '$ref'" >&2; exit 2; }
exec python3 -I - "$ref" <<'PY'
import subprocess, sys, re
import xml.etree.ElementTree as ET

ref = sys.argv[1]
RES = "app/src/main/res"
OK = RES + "/translation-stale-ok.txt"

def git(*args):
    return subprocess.run(["git", *args], check=True, capture_output=True, text=True).stdout

def strings(text):
    out = {}
    root = ET.fromstring(text)
    for e in root:
        if e.tag in ("string", "plurals", "string-array") and e.get("translatable") != "false":
            out[e.get("name")] = "".join(e.itertext())
    return out

def load(rev, d):
    files = [f for f in git("ls-tree", "-r", "--name-only", rev, f"{RES}/{d}/").splitlines() if f.endswith(".xml")] if rev != "WORKTREE" else None
    merged = {}
    if rev == "WORKTREE":
        import glob
        for f in glob.glob(f"{RES}/{d}/*.xml"):
            merged.update(strings(open(f, encoding="utf-8").read()))
    else:
        for f in files:
            merged.update(strings(git("show", f"{rev}:{f}")))
    return merged

allowed = set()
try:
    for line in open(OK, encoding="utf-8"):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        m = re.match(r"^(\S+)\s+(\S+)\s+#\s*\S", line)
        if not m:
            print(f"check-stale-translations: bad line in translation-stale-ok.txt (want '<dir|*> <key> # reason'): {line}", file=sys.stderr)
            sys.exit(2)
        allowed.add((m.group(1), m.group(2)))
except FileNotFoundError:
    pass

base_then, base_now = load(ref, "values"), load("WORKTREE", "values")
changed = sorted(k for k in base_now if k in base_then and base_now[k] != base_then[k])
locales = sorted({f.split("/")[4] for f in git("ls-tree", "-r", "--name-only", "HEAD", RES + "/").splitlines()
                  if re.match(r"values-.+/", f.split(RES + "/")[-1] + "/") and f.endswith(".xml")})
problems = []
for d in locales:
    then, now = load(ref, d), load("WORKTREE", d)
    for k in changed:
        if k in then and k in now and then[k] == now[k] and (d, k) not in allowed and ("*", k) not in allowed:
            problems.append(f"{d}  {k}")
if problems:
    print(f"check-stale-translations: {len(problems)} translation(s) still say what the English said at {ref}:", file=sys.stderr)
    for p in problems:
        print("   " + p, file=sys.stderr)
    print("Retranslate them, or add '<dir|*> <key> # reason' to app/src/main/res/translation-stale-ok.txt.", file=sys.stderr)
    sys.exit(1)
print(f"check-stale-translations: {len(changed)} English string(s) changed since {ref}; every locale has a newer text for each")
PY
