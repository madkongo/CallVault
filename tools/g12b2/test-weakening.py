#!/usr/bin/env python3
"""test-weakening.py <base> <head> [--repo dir]   (BabApps #484, G12-B2)

Reports how a batch weakened the checks, from the diff of the test sources and guard files (app/src/test, tools/):
  REMOVED-ASSERT  file:line  <the assert line>  =>  <nearest added assert line in the same hunk, or NONE>
  REMOVED-SAMPLE  file:line  <a removed sample / probe / unsafe line with no identical line added back>
  CEILING-UP      file  NAME  old -> new      (a *CEILING constant that went up)
  BASELINE-UP     file  path  old -> new      (a guards/*.txt count that went up, or a row added to an existing baseline)
Exit 1 if a ceiling or a baseline went up, else 0. `test-weakening.py --selftest` runs the fixtures."""
import argparse
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import g12lib as L  # noqa: E402

HERE = os.path.dirname(os.path.abspath(__file__))
HUNK = re.compile(r"^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@")
ASSERT = re.compile(r"\b(?:assert\w*|fail|check|require|verify)\s*\(")
SAMPLE = re.compile(r"(?i)\b(?:sample|probe|unsafe|mustTrip|mustFail)\w*")
CEILING = re.compile(r"\b(?:const\s+)?val\s+(\w*(?:CEILING|Ceiling|BASELINE_MAX|MAX_SITES)\w*)\b[^=\n]*=\s*(\d[\d_]*)")
BASELINE_ROW = re.compile(r"^(\S+) (\d+) # ")
SCOPE = ("app/src/test/", "tools/")


def parse(diff):
    """[(path, [(kind, old_line, new_line, text)])] per hunk; kind is '-' or '+'."""
    files, path, hunk, old_n, new_n = [], None, None, 0, 0
    for line in diff.splitlines():
        if line.startswith("diff --git"):
            m = re.match(r"diff --git a/(.*) b/(.*)$", line)
            path = m.group(2) if m else None
            hunk = None
        elif line.startswith("--- ") or line.startswith("+++ "):
            continue
        elif line.startswith("@@"):
            m = HUNK.match(line)
            old_n, new_n = int(m.group(1)), int(m.group(3))
            hunk = []
            files.append((path, hunk))
        elif hunk is not None and line[:1] in "+-":
            if line[0] == "-":
                hunk.append(("-", old_n, None, line[1:])); old_n += 1
            else:
                hunk.append(("+", None, new_n, line[1:])); new_n += 1
    return files


def analyse(diff, new_baselines):
    lines, bad = [], False
    added_all = {}
    for path, hunk in parse(diff):
        for k, _, _, t in hunk:
            if k == "+":
                added_all.setdefault(path, []).append(t.strip())
    for path, hunk in parse(diff):
        removed = [h for h in hunk if h[0] == "-"]
        added = [h for h in hunk if h[0] == "+"]
        for _, ln, _, text in removed:
            t = text.strip()
            if path.endswith(".kt") and ASSERT.search(t) and not t.startswith(("//", "*")):
                repl = next((a for a in added if ASSERT.search(a[3])), None)
                lines.append("REMOVED-ASSERT %s:%d %s => %s" % (path, ln, t, ("%s:%d %s" % (path, repl[2], repl[3].strip())) if repl else "NONE"))
            elif path.endswith(".kt") and SAMPLE.search(t) and not t.startswith(("//", "*", "/*")) and t not in added_all.get(path, []):
                lines.append("REMOVED-SAMPLE %s:%d %s" % (path, ln, t))
            m = CEILING.search(t)
            if m and path.endswith(".kt"):
                name, old = m.group(1), int(m.group(2).replace("_", ""))
                for a in added:
                    am = CEILING.search(a[3])
                    if am and am.group(1) == name and int(am.group(2).replace("_", "")) > old:
                        lines.append("CEILING-UP %s %s %d -> %d" % (path, name, old, int(am.group(2).replace("_", ""))))
                        bad = True
            bm = BASELINE_ROW.match(t)
            if bm and "/guards/" in path and path.endswith(".txt"):
                for a in added:
                    am = BASELINE_ROW.match(a[3])
                    if am and am.group(1) == bm.group(1) and int(am.group(2)) > int(bm.group(2)):
                        lines.append("BASELINE-UP %s %s %s -> %s" % (path, bm.group(1), bm.group(2), am.group(2)))
                        bad = True
    # a row added to an EXISTING baseline (not a new file) is a rise too
    for path, hunk in parse(diff):
        if "/guards/" in path and path.endswith(".txt") and path not in new_baselines:
            old_paths = {BASELINE_ROW.match(h[3]).group(1) for h in hunk if h[0] == "-" and BASELINE_ROW.match(h[3])}
            for k, _, n, t in hunk:
                m = BASELINE_ROW.match(t) if k == "+" else None
                if m and m.group(1) not in old_paths:
                    lines.append("BASELINE-UP %s %s new row (%s)" % (path, m.group(1), m.group(2)))
                    bad = True
    return lines, bad


def run(argv, out=sys.stdout):
    ap = argparse.ArgumentParser(prog="test-weakening.py")
    ap.add_argument("base")
    ap.add_argument("head")
    ap.add_argument("--repo")
    a = ap.parse_args(argv)
    repo = L.repo_root(a.repo)
    diff = L.git(repo, "diff", "-U0", "--no-color", "--no-ext-diff", a.base, a.head, "--", *[s.rstrip("/") for s in SCOPE])
    added_files = set(L.git(repo, "diff", "--name-only", "--diff-filter=A", a.base, a.head).split())
    lines, bad = analyse(diff, added_files)
    for line in lines:
        out.write(line + "\n")
    if not lines:
        out.write("test-weakening: nothing weakened\n")
    return 1 if bad else 0


def selftest():
    import io
    import shutil
    import subprocess
    import tempfile
    d = tempfile.mkdtemp(prefix="weak-")
    try:
        subprocess.run(["git", "init", "-q", d], check=True)

        def put(name, files):
            for rel, src in files.items():
                p = os.path.join(d, rel)
                os.makedirs(os.path.dirname(p), exist_ok=True)
                shutil.copy(os.path.join(HERE, "testdata/weakening", name, src), p)
            subprocess.run(["git", "-C", d, "add", "-A"], check=True)
            subprocess.run(["git", "-C", d, "-c", "core.hooksPath=/dev/null", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", name], check=True)
            return L.git(d, "rev-parse", "HEAD").strip()

        files = {"app/src/test/java/com/baba/callvault/guards/FooTest.kt": "FooTest.kt.txt", "app/src/test/resources/guards/Foo.txt": "Foo.txt"}
        base = put("base", files)
        head = put("head", files)
        buf = io.StringIO()
        code = run([base, head, "--repo", d], buf)
        want = open(os.path.join(HERE, "testdata/weakening/expected.txt")).read()
        assert buf.getvalue() == want, "output differs:\n%s\n--- want ---\n%s" % (buf.getvalue(), want)
        assert code == 1, "a ceiling went up: exit 1"
        buf2 = io.StringIO()
        assert run([base, base, "--repo", d], buf2) == 0 and "nothing weakened" in buf2.getvalue()
    finally:
        shutil.rmtree(d, ignore_errors=True)
    print("test-weakening selftest: ok")
    return 0


if __name__ == "__main__":
    if "--selftest" in sys.argv:
        sys.exit(selftest())
    sys.exit(run(sys.argv[1:]))
