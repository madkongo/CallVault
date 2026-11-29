#!/usr/bin/env python3
"""site-list.py <batch> [--base <rev>] [--files f1 f2 ...] [--repo dir]   (BabApps #484, G12-B2)

Prints, as TSV, every log call of a batch's files that is still legacy (a sink call whose arguments carry a string and no
SafeLine):  file:line <TAB> sink <TAB> old-text <TAB> interpolated values.
The batch's files are the globs of app/src/test/resources/guard-sites/G12B2-batches.tsv; --files replaces them.
--base <rev> reads the files as they were at that revision (the list a fixer starts from), not the working tree.
The sinks are the always-on ones of AlwaysOnLogScanGuardTest plus AppLogger and SetupLog. `site-list.py --selftest` runs the fixtures."""
import argparse
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import g12lib as L  # noqa: E402

HERE = os.path.dirname(os.path.abspath(__file__))


def rows_for(repo, files, rev):
    out = []
    for f in files:
        src = L.show(repo, rev, f)
        if src is None:
            continue
        shown = f
        for root in (L.PKG, L.DEBUG_PKG):
            if f.startswith(root):
                shown = f[len(root):] if root == L.PKG else "debug/" + f[len(root):]
        for c in L.calls(src):
            if L.is_legacy(c):
                out.append(("%s:%d" % (shown, c.line), c.sink, L.old_text(c), ", ".join(c.interps)))
    return out


def run(argv, out=sys.stdout):
    ap = argparse.ArgumentParser(prog="site-list.py")
    ap.add_argument("batch", nargs="?")
    ap.add_argument("--base")
    ap.add_argument("--files", nargs="*")
    ap.add_argument("--repo")
    a = ap.parse_args(argv)
    if not a.batch and not a.files:
        ap.error("a batch name (or --files) is required")
    repo = L.repo_root(a.repo)
    files = a.files if a.files else L.batch_files(repo, a.batch, a.base)
    if a.files:
        files = [f if f.startswith("app/") else L.PKG + f for f in files]
    for row in rows_for(repo, files, a.base):
        out.write("\t".join(row) + "\n")
    return 0


def selftest():
    import io
    import shutil
    import subprocess
    import tempfile
    d = tempfile.mkdtemp(prefix="sitelist-")
    try:
        subprocess.run(["git", "init", "-q", d], check=True)
        pkg = os.path.join(d, L.PKG)
        os.makedirs(pkg)
        gs = os.path.join(d, L.GUARD_SITES)
        os.makedirs(gs)
        shutil.copy(os.path.join(HERE, "testdata/sitelist/Legacy.kt.txt"), os.path.join(pkg, "Legacy.kt"))
        shutil.copy(os.path.join(HERE, "testdata/sitelist/Other.kt.txt"), os.path.join(pkg, "Other.kt"))
        with open(os.path.join(gs, "G12B2-batches.tsv"), "w") as f:
            f.write("# test\nT1\tLegacy.kt\nT2\tOther.kt\n")
        subprocess.run(["git", "-C", d, "add", "-A"], check=True)
        subprocess.run(["git", "-C", d, "-c", "core.hooksPath=/dev/null", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "base"], check=True)
        buf = io.StringIO()
        run(["T1", "--repo", d], buf)
        want = open(os.path.join(HERE, "testdata/sitelist/expected.tsv")).read()
        assert buf.getvalue() == want, "T1 output differs:\n%s\n--- want ---\n%s" % (buf.getvalue(), want)
        # --files overrides the batch; --base reads the committed text even when the working tree changed
        open(os.path.join(pkg, "Legacy.kt"), "w").write("object X { fun f() { AppLogger.i(TAG, \"changed $z\") } }\n")
        buf2 = io.StringIO()
        run(["T1", "--base", "HEAD", "--repo", d], buf2)
        assert buf2.getvalue() == want, "--base must read the committed file"
        buf3 = io.StringIO()
        run(["--files", "Legacy.kt", "--repo", d], buf3)
        assert buf3.getvalue().startswith("Legacy.kt:1\tAppLogger.i\t\"changed $z\"\t$z"), buf3.getvalue()
        buf4 = io.StringIO()
        run(["T2", "--repo", d], buf4)
        assert buf4.getvalue() == "", "a typed-only file lists nothing: %r" % buf4.getvalue()
    finally:
        shutil.rmtree(d, ignore_errors=True)
    print("site-list selftest: ok")
    return 0


if __name__ == "__main__":
    if "--selftest" in sys.argv:
        sys.exit(selftest())
    sys.exit(run(sys.argv[1:]))
