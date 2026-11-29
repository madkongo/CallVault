"""Shared helpers for the G12-B2 batch tools (BabApps #484): a Kotlin comment/string masker, call finder, git access.
python3 stdlib only. The scanning is textual, like the JVM guards (GuardKit): it reports, a human reads."""
import fnmatch
import os
import re
import subprocess
import sys

PKG = "app/src/main/java/com/baba/callvault/"
DEBUG_PKG = "app/src/debug/java/com/baba/callvault/"
GUARD_SITES = "app/src/test/resources/guard-sites/"

# The always-on / log sinks: AlwaysOnLogScanGuardTest.BASE_SINKS plus AppLogger and SetupLog (the debug log and the setup journal).
SINK = re.compile(
    r"(?<![\w.])(?:"
    r"AppLogger\.[vdiwe]|SetupLog\.[vdiwe]|SetupJournal\.record|RecordingJournal\.\w+|"
    r"CallEndLog\.(?:record|decision)|CallDecisionJournal\.record|alwaysOnFile\.record|TransportTimeline\.\w+|"
    r"UsbDebuggingEvents\.record|DriveCopyJournal\.record|(?:\w+\.)?(?:journal|timeline)"
    r")\s*\("
)
KEYWORDS = {"if", "else", "when", "it", "this", "null", "true", "false", "is", "in", "as", "return", "val", "var", "fun", "to"}


def git(repo, *args):
    r = subprocess.run(["git", "-C", repo, *args], capture_output=True, text=True)
    if r.returncode != 0:
        raise SystemExit("git %s failed: %s" % (" ".join(args), r.stderr.strip()))
    return r.stdout


def show(repo, rev, path):
    """File text at [rev] ('' for the working tree is read from disk), or None when it does not exist there."""
    if rev in (None, ""):
        p = os.path.join(repo, path)
        return open(p, encoding="utf-8").read() if os.path.isfile(p) else None
    r = subprocess.run(["git", "-C", repo, "show", "%s:%s" % (rev, path)], capture_output=True, text=True)
    return r.stdout if r.returncode == 0 else None


def _skip_string(s, i):
    """Index just after the string literal opening at s[i] == '"' (not raw)."""
    i += 1
    n = len(s)
    while i < n:
        c = s[i]
        if c == "\\":
            i += 2
        elif c == '"':
            return i + 1
        elif c == "$" and i + 1 < n and s[i + 1] == "{":
            i = _skip_template(s, i + 2)
        elif c == "\n":
            return i
        else:
            i += 1
    return n


def _skip_template(s, i):
    depth = 1
    n = len(s)
    while i < n and depth > 0:
        c = s[i]
        if c == "{":
            depth += 1
            i += 1
        elif c == "}":
            depth -= 1
            i += 1
        elif c == '"':
            i = _skip_string(s, i)
        else:
            i += 1
    return i


def clean(src):
    """(code, masked): comments blanked in both, string contents blanked too in masked. Same length, same offsets."""
    code = list(src)
    masked = list(src)

    def blank(buf, a, b):
        for k in range(a, min(b, len(buf))):
            if buf[k] != "\n":
                buf[k] = " "

    i, n = 0, len(src)
    while i < n:
        c = src[i]
        if src.startswith("//", i):
            e = src.find("\n", i)
            e = n if e < 0 else e
            blank(code, i, e); blank(masked, i, e); i = e
        elif src.startswith("/*", i):
            e = src.find("*/", i + 2)
            e = n if e < 0 else e + 2
            blank(code, i, e); blank(masked, i, e); i = e
        elif src.startswith('"""', i):
            e = src.find('"""', i + 3)
            e = n if e < 0 else e + 3
            blank(masked, i + 3, e - 3); i = e
        elif c == '"':
            e = _skip_string(src, i)
            blank(masked, i + 1, e - 1); i = e
        elif c == "'":
            m = re.match(r"'(?:\\.[^']{0,6}|[^\\'])'", src[i:i + 10])
            if m:
                blank(masked, i + 1, i + m.end() - 1); i += m.end()
            else:
                i += 1
        else:
            i += 1
    return "".join(code), "".join(masked)


def matching(masked, open_at):
    pairs = {"(": ")", "{": "}", "[": "]"}
    o = masked[open_at]
    c = pairs[o]
    depth = 0
    for i in range(open_at, len(masked)):
        if masked[i] == o:
            depth += 1
        elif masked[i] == c:
            depth -= 1
            if depth == 0:
                return i
    return -1


def split_args(masked, code, open_at, close_at):
    """Top-level arguments of the call between the parens: a list of (start, end) offsets."""
    out, depth, start = [], 0, open_at + 1
    for i in range(open_at + 1, close_at):
        c = masked[i]
        if c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
        elif c == "," and depth == 0:
            out.append((start, i)); start = i + 1
    if masked[start:close_at].strip():
        out.append((start, close_at))
    return out


def norm(text):
    return re.sub(r"\s+", " ", text).strip()


def line_of(text, offset):
    return text.count("\n", 0, offset) + 1


INTERP = re.compile(r"\$\{([^{}]*(?:\{[^{}]*\}[^{}]*)*)\}|\$([A-Za-z_]\w*)")


def string_parts(arg_code):
    """The string literals of an argument expression (the source text of each, with quotes)."""
    out, i, n = [], 0, len(arg_code)
    while i < n:
        if arg_code.startswith('"""', i):
            e = arg_code.find('"""', i + 3)
            e = n if e < 0 else e + 3
            out.append(arg_code[i:e]); i = e
        elif arg_code[i] == '"':
            e = _skip_string(arg_code, i)
            out.append(arg_code[i:e]); i = e
        else:
            i += 1
    return out


def interpolations(arg_code):
    """The `$x` / `${expr}` texts inside the string literals of [arg_code], in order."""
    vals = []
    for s in string_parts(arg_code):
        for m in INTERP.finditer(s):
            vals.append(m.group(0))
    return vals


def identifiers(interp):
    """The identifiers that a `$x` / `${expr}` names: its roots, not members (`files.size` -> files)."""
    expr = interp[2:-1] if interp.startswith("${") else interp[1:]
    expr = re.sub(r'"(?:\\.|[^"\\])*"', " ", expr)
    ids = []
    for m in re.finditer(r"(?<![\w.])([A-Za-z_]\w*)", expr):
        w = m.group(1)
        if w in KEYWORDS:
            continue
        ids.append(w)
    return ids


class Call:
    def __init__(self, sink, line, text, args, interps, typed):
        self.sink, self.line, self.text, self.args, self.interps, self.typed = sink, line, text, args, interps, typed


def calls(src):
    """Every sink call of [src]: Call(sink, line, normalised text, [arg texts], [interpolations], typed)."""
    code, masked = clean(src)
    out = []
    for m in SINK.finditer(masked):
        open_at = m.end() - 1
        close = matching(masked, open_at)
        if close < 0:
            continue
        # a declaration (`fun journal(`) is not a call
        if re.search(r"\bfun\s+(?:\w+\.)?$", masked[max(0, m.start() - 20):m.start()]):
            continue
        spans = split_args(masked, code, open_at, close)
        args = [norm(code[a:b]) for a, b in spans]
        body = code[open_at + 1:close]
        out.append(Call(re.sub(r"\s+", "", m.group(0)).rstrip("("), line_of(src, m.start()), norm(code[m.start():close + 1]), args,
                        interpolations(body), "SafeLine" in body))
    return out


def is_legacy(call):
    """A sink call that still carries a text: a string literal in its arguments, and no SafeLine."""
    return (not call.typed) and any('"' in a for a in call.args)


def old_text(call):
    for a in call.args:
        if '"' in a:
            return a
    return call.args[-1] if call.args else ""


def batch_files(repo, batch, rev=None):
    """The files of [batch] (G12B2-batches.tsv: batch TAB glob, relative to com/baba/callvault/), as repo-relative paths."""
    tsv = show(repo, rev, GUARD_SITES + "G12B2-batches.tsv")
    if tsv is None:
        tsv = show(repo, None, GUARD_SITES + "G12B2-batches.tsv")
    if tsv is None:
        raise SystemExit("no %sG12B2-batches.tsv" % GUARD_SITES)
    globs = []
    for line in tsv.splitlines():
        if not line.strip() or line.startswith("#"):
            continue
        cols = line.split("\t")
        if cols[0] == batch and len(cols) > 1:
            globs.append(cols[1].strip())
    if not globs:
        raise SystemExit("no rows for batch '%s' in G12B2-batches.tsv" % batch)
    found = []
    for root in (PKG, DEBUG_PKG):
        base = os.path.join(repo, root)
        for dirpath, _, names in os.walk(base):
            for nm in names:
                if not nm.endswith(".kt"):
                    continue
                rel = os.path.relpath(os.path.join(dirpath, nm), base).replace(os.sep, "/")
                if any(glob_match(g, rel) for g in globs):
                    found.append(root + rel)
    return sorted(found)


def glob_match(glob, rel):
    """`*` is one path segment's characters, `**` is any path (as LegacyAlwaysOnOptInTest.globToRegex)."""
    rx = ""
    i = 0
    while i < len(glob):
        if glob.startswith("**", i):
            rx += ".*"; i += 2
        elif glob[i] == "*":
            rx += "[^/]*"; i += 1
        else:
            rx += re.escape(glob[i]); i += 1
    return re.fullmatch(rx, rel) is not None


def repo_root(arg):
    return arg or git(os.getcwd(), "rev-parse", "--show-toplevel").strip()
