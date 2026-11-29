#!/usr/bin/env python3
"""dropped-values.py <base> <head> [--repo dir]   (BabApps #484, G12-B2)

For each REMOVED legacy log call that interpolated a value ($x or ${...}), finds the SafeLine call that replaced it (same file,
the same function as the change or within 15 lines of it) and lists the interpolated identifiers that appear in NO argument of
the new call:   file:line DROPPED x, y     (file:line is the removed call in <base>)
No replacing SafeLine near the change prints   file:line NO-REPLACEMENT x, y.
A heuristic, it REPORTS and never fails (exit 0). `dropped-values.py --selftest` runs the fixtures."""
import argparse
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import g12lib as L  # noqa: E402

HERE = os.path.dirname(os.path.abspath(__file__))
NEAR = 15
HUNK = re.compile(r"^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@")


def hunks(repo, base, head, path):
    """(old_start, old_len, new_start, new_len) of every hunk of [path] between the two revisions."""
    diff = L.git(repo, "diff", "-U0", "--no-color", "--no-ext-diff", base, head, "--", path)
    out = []
    for line in diff.splitlines():
        m = HUNK.match(line)
        if m:
            out.append((int(m.group(1)), int(m.group(2) or 1), int(m.group(3)), int(m.group(4) or 1)))
    return out


def function_bounds(src):
    """(start_line, end_line) of every function with a block body in [src]."""
    code, masked = L.clean(src)
    out = []
    for m in re.finditer(r"\bfun\b[^(){}=;]*?\w+\s*\(", masked):
        close = L.matching(masked, m.end() - 1)
        if close < 0:
            continue
        j = close + 1
        while j < len(masked) and masked[j] not in "{=\n;":
            j += 1
        if j < len(masked) and masked[j] == "{":
            end = L.matching(masked, j)
            if end > 0:
                out.append((L.line_of(src, m.start()), L.line_of(src, end)))
    return out


def candidates(head_calls, head_fns, new_start, new_len, other_ranges):
    lo, hi = new_start - NEAR, new_start + max(new_len, 1) - 1 + NEAR
    anchor = new_start
    fn = [f for f in head_fns if f[0] <= anchor <= f[1]]
    fn = min(fn, key=lambda f: f[1] - f[0]) if fn else None
    out = []
    for c in head_calls:
        if not c.typed:
            continue
        if any(a <= c.line <= b for a, b in other_ranges):
            continue   # a typed call inside ANOTHER hunk belongs to that change
        if lo <= c.line <= hi or (fn and fn[0] <= c.line <= fn[1]):
            out.append(c)
    return out


def dropped_in(removed, new_calls):
    ids = []
    for interp in removed.interps:
        for i in L.identifiers(interp):
            if i not in ids:
                ids.append(i)
    present = " ".join(" ".join(c.args) for c in new_calls)
    return [i for i in ids if not re.search(r"(?<![\w.])%s\b" % re.escape(i), present)], ids


def report(repo, base, head, out):
    names = L.git(repo, "diff", "--name-only", "--diff-filter=M", base, head, "--", "app/src/main", "app/src/debug").split()
    for path in sorted(n for n in names if n.endswith(".kt")):
        old, new = L.show(repo, base, path), L.show(repo, head, path)
        if old is None or new is None:
            continue
        old_calls = [c for c in L.calls(old) if L.is_legacy(c) and c.interps]
        head_calls = L.calls(new)
        head_fns = function_bounds(new)
        hk = hunks(repo, base, head, path)
        kept = {}
        for c in head_calls:
            kept[c.text] = kept.get(c.text, 0) + 1
        for c in old_calls:
            if kept.get(c.text, 0) > 0:      # the same call text is still there: not removed
                kept[c.text] -= 1
                continue
            h = next((h for h in hk if h[0] <= c.line < h[0] + max(h[1], 1)), None)
            if h is None:
                continue
            mine = [x for x in old_calls if h[0] <= x.line < h[0] + max(h[1], 1)]
            others = [(x[2], x[2] + max(x[3], 1) - 1) for x in hk if x is not h]
            new_in = candidates(head_calls, head_fns, h[2], h[3], others)
            # several calls removed by one hunk and as many typed ones added there: pair them in order
            added = [x for x in new_in if h[2] <= x.line <= h[2] + max(h[3], 1) - 1]
            use = [added[mine.index(c)]] if len(mine) > 1 and len(added) == len(mine) else new_in
            where = "%s:%d" % (path.replace(L.PKG, "").replace(L.DEBUG_PKG, "debug/"), c.line)
            if not use:
                ids = dropped_in(c, [])[1]
                out.write("%s NO-REPLACEMENT %s\n" % (where, ", ".join(ids)))
                continue
            gone, _ = dropped_in(c, use)
            if gone:
                out.write("%s DROPPED %s\n" % (where, ", ".join(gone)))


def run(argv, out=sys.stdout):
    ap = argparse.ArgumentParser(prog="dropped-values.py")
    ap.add_argument("base")
    ap.add_argument("head")
    ap.add_argument("--repo")
    a = ap.parse_args(argv)
    report(L.repo_root(a.repo), a.base, a.head, out)
    return 0


def selftest():
    import io
    import shutil
    import subprocess
    d = __import__("tempfile").mkdtemp(prefix="dropped-")
    try:
        pkg = os.path.join(d, L.PKG)
        os.makedirs(pkg)
        subprocess.run(["git", "init", "-q", d], check=True)

        def commit(name):
            shutil.copy(os.path.join(HERE, "testdata/dropped/%s.kt.txt" % name), os.path.join(pkg, "Moved.kt"))
            subprocess.run(["git", "-C", d, "add", "-A"], check=True)
            subprocess.run(["git", "-C", d, "-c", "core.hooksPath=/dev/null", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", name], check=True)
            return L.git(d, "rev-parse", "HEAD").strip()

        base, head = commit("base"), commit("head")
        buf = io.StringIO()
        run([base, head, "--repo", d], buf)
        want = open(os.path.join(HERE, "testdata/dropped/expected.txt")).read()
        assert buf.getvalue() == want, "output differs:\n%s\n--- want ---\n%s" % (buf.getvalue(), want)
    finally:
        shutil.rmtree(d, ignore_errors=True)
    print("dropped-values selftest: ok")
    return 0


if __name__ == "__main__":
    if "--selftest" in sys.argv:
        sys.exit(selftest())
    sys.exit(run(sys.argv[1:]))
