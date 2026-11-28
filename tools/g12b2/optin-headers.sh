#!/usr/bin/env bash
# G12-B2 (BabApps #484, design W3-G12B2 §7.1): writes `@file:OptIn(...LegacyAlwaysOnLine::class)` into every Kotlin file the
# compiler says calls a String form of an always-on sink without opting in. Compiler-driven, so a header goes exactly where the
# marker is used and nowhere else. Re-run after every rebase (a merged batch adds callers).
#
#   tools/g12b2/optin-headers.sh <gradle-output.log> [more logs]
#
# Get the log from `./gradlew compileDebugKotlin` (main files only; test sources get the opt-in from the build, not a header).
# A file that already has `@file:OptIn(...)` gets the marker added inside it; any other file gets a new line before its
# `package` (after its other `@file:` lines). Prints the files it changed; changes nothing for a file that already has it.
set -euo pipefail
[ "$#" -ge 1 ] || { echo "usage: $0 <gradle-output.log> [more logs]" >&2; exit 2; }
exec python3 -I - "$@" <<'PY'
import re, sys

MARKER = "com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class"
# The compiler prints the marker's own message (the RequiresOptIn text), so that text is what is matched.
ERROR = re.compile(r"^e: (?:file://)?(?P<path>/\S+?\.kt):\d+:\d+ Always-on lines are typed only \(BabApps #484\)")

files = set()
for log in sys.argv[1:]:
    with open(log, encoding="utf-8", errors="replace") as f:
        for line in f:
            m = ERROR.match(line.strip())
            if m and re.search(r"/src/(?:main|debug)/", m.group("path")):
                files.add(m.group("path"))

changed = []
for path in sorted(files):
    with open(path, encoding="utf-8") as f:
        text = f.read()
    if re.search(r"^@file:OptIn\([^)]*\bLegacyAlwaysOnLine::class", text, re.M):
        continue
    existing = re.search(r"^@file:OptIn\(([^)]*)\)", text, re.M)
    if existing:
        inner = existing.group(1).rstrip().rstrip(",")
        text = text[:existing.start(1)] + inner + ", " + MARKER + text[existing.end(1):]
    else:
        lines = text.split("\n")
        at = None
        last_file_annotation = None
        for i, line in enumerate(lines):
            if line.startswith("@file:"):
                last_file_annotation = i
            if line.startswith("package "):
                at = i
                break
        if at is None:
            print("no package line, skipped: " + path, file=sys.stderr)
            continue
        header = "@file:OptIn(" + MARKER + ")"
        if last_file_annotation is not None:
            lines.insert(last_file_annotation + 1, header)
        else:
            lines[at:at] = [header, ""]
        text = "\n".join(lines)
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)
    changed.append(path)

for p in changed:
    print(p)
print(f"{len(changed)} files changed, {len(files)} named by the compiler", file=sys.stderr)
PY
