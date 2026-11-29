#!/usr/bin/env python3
"""dropped-values.py <base> <head> [--repo dir]   (BabApps #484, G12-B2)

Scans EVERY string literal that a change removed from app/src/main (or app/src/debug) and that interpolates a value (`$x`, `${a.b.c}`)
or carries a `key=` label: log sinks, string-building helpers (logLine, safeLine bodies) and non-sink calls such as
`retryLater("model ${model.id} ...")` alike. For each one it compares
  - its value paths (`f.romDisplay`, `Build.MODEL`, `model.id`: the full dotted path, never just the root), and
  - its `key=` labels (`maker=`, `rom=`)
with everything ADDED in the same file (any Arg, template text or call; the added text of template files counts for the labels),
and prints those with no counterpart:   file:line DROPPED model.id, maker=      (file:line is the removed literal in <base>)
When a removed `${x.fn()}` has no counterpart, the labels of `fun fn(` in the base tree are checked too: what its text carried.
Type and object names (`CallEndLog`), constants and `it` are not values and are never reported.
A heuristic, it REPORTS and never fails (exit 0). `dropped-values.py --selftest` runs the fixtures."""
import argparse
import os
import re
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import g12lib as L  # noqa: E402

HERE = os.path.dirname(os.path.abspath(__file__))
HUNK = re.compile(r"^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@")
# trailing members that only reshape a value: `state.lowercase()` is `state`
STD_TAIL = {"lowercase", "uppercase", "toString", "simpleName", "javaClass", "orEmpty", "trim", "size", "length", "joinToString",
            "ifEmpty", "take", "hashCode", "ordinal", "toInt", "toLong", "isEmpty", "isNullOrEmpty", "let", "also", "run", "apply"}
NOT_VALUE_ROOTS = {"com", "java", "javax", "android", "kotlin", "kotlinx"}   # a fully qualified name is a type, not a value
# a value that came from an exception is carried by Arg.failure / Arg.cls / Arg.error
FAILURE_WORD = re.compile(r"(fail|error|exception|throwable|cause|class)", re.I)
FAILURE_ARGS = {"failure", "cls", "error", "exception", "failureclass", "errorclass"}
PATH = re.compile(r"(?<![\w.])([A-Za-z_]\w*(?:\??\.[A-Za-z_]\w*(?:\(\))?)*)")
LABEL = re.compile(r"(?<![\w$=])([a-z][A-Za-z_]+)=(?!=)")
INTERP_RE = re.compile(r"\$\{(?:[^{}]|\{[^{}]*\})*\}|\$[A-Za-z_]\w*")
LIT = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\\n])*"')
INNER_STR = re.compile(r'"(?:\\.|[^"\\])*"')


def string_literals(src):
    """(line, text) of every top-level string literal of [src] (comments ignored)."""
    code, masked = L.clean(src)
    out, i, n = [], 0, len(code)
    while i < n:
        if masked.startswith('"""', i):
            e = code.find('"""', i + 3)
            e = n if e < 0 else e + 3
            out.append((L.line_of(src, i), code[i:e]))
            i = e
        elif masked[i] == '"':
            e = L._skip_string(code, i)
            out.append((L.line_of(src, i), code[i:e]))
            i = e
        else:
            i += 1
    return out


def value_paths(literal):
    """Dotted value paths the interpolations of [literal] name: `f.romDisplay`, `Build.MODEL`, `n`. No types, objects or constants."""
    out = []
    for interp in L.interpolations(literal):
        expr = interp[2:-1] if interp.startswith("${") else interp[1:]
        expr = INNER_STR.sub(" ", expr)
        for m in PATH.finditer(expr):
            segs = [x[:-2] if x.endswith("()") else x for x in m.group(1).replace("?.", ".").split(".")]
            if segs[0] in L.KEYWORDS or segs[0] in NOT_VALUE_ROOTS:
                continue
            platform = segs[0] == "Build" and len(segs) > 1 and segs[1] != "VERSION"     # Build.MODEL is a value, the rest of Build is not
            if segs[0][0].isupper() and not platform:
                continue
            while len(segs) > 1 and segs[-1] in STD_TAIL:
                segs.pop()
            path = ".".join(segs)
            if path not in out:
                out.append(path)
    return out


def labels_of(literal):
    """`key=` labels in the fixed text of [literal] (interpolations removed)."""
    return [m.group(1) for m in LABEL.finditer(INTERP_RE.sub(" ", literal))]


def tokens(text):
    """Identifiers and words of [text], lowercased; ALL_CAPS names (enum constants, template names) are not values and are left out."""
    return {t.lower() for t in re.findall(r"[A-Za-z_]\w*", text) if t != t.upper()}


def covered(word, toks):
    """[word] has a counterpart: an added identifier or word equal to it, or one that contains it (`model` in `deviceModel`)."""
    w = word.lower()
    if FAILURE_WORD.search(w) and toks & FAILURE_ARGS:
        return True
    return w in toks or (len(w) >= 3 and any(w in t for t in toks))


def changed_lines(repo, base, head, path):
    """(removed old line numbers, added new line numbers) of [path] between the two revisions."""
    diff = L.git(repo, "diff", "-U0", "--no-color", "--no-ext-diff", base, head, "--", path)
    gone, added, o, n = set(), set(), 0, 0
    for line in diff.splitlines():
        m = HUNK.match(line)
        if m:
            o, n = int(m.group(1)), int(m.group(3))
        elif line.startswith("-") and not line.startswith("---"):
            gone.add(o)
            o += 1
        elif line.startswith("+") and not line.startswith("+++"):
            added.add(n)
            n += 1
    return gone, added


DECL = re.compile(r"\b\w+\s*:\s*[A-Z][\w.]*(?:<[^>]*>)?\??")


def added_code(new, added):
    """The code (no comments) of the added lines; a `name: Type` declaration is not a use of `name`."""
    code, _ = L.clean(new)
    text = "\n".join(t for i, t in enumerate(code.splitlines(), 1) if i in added)
    return DECL.sub(" ", text)


def helper_labels(repo, base, name):
    """Labels of the string literals in the 12 lines from `fun <name>(` in the base tree: what a removed `${x.name()}` carried."""
    pat = r"fun[[:space:]]+(\w+\.)?%s[[:space:]]*\(" % re.escape(name)
    r = subprocess.run(["git", "-C", repo, "grep", "-n", "-A12", "-E", pat, base, "--", "app/src/main", "app/src/debug"],
                       capture_output=True, text=True)
    out = r.stdout if r.returncode in (0, 1) else ""      # 1 is "no match": the helper is not in the tree
    labels = []
    for line in out.splitlines():
        for lit in LIT.findall(line):
            labels.extend(labels_of(lit))
    return list(dict.fromkeys(labels))


def param_callers(old, new, line, param):
    """The value paths that callers in [new] pass for [param] of the function enclosing [line] in [old]: `reason <- model.id`."""
    code, masked = L.clean(old)
    funs = [m for m in re.finditer(r"\bfun\s+(?:[\w.<>?]+\.)?(\w+)\s*\(", masked) if L.line_of(old, m.start()) <= line]
    if not funs:
        return []
    m = funs[-1]
    close = L.matching(masked, m.end() - 1)
    if close < 0:
        return []
    names = []
    for a, b in L.split_args(masked, code, m.end() - 1, close):
        mm = re.match(r"\s*(?:vararg\s+)?(\w+)\s*:", code[a:b])
        names.append(mm.group(1) if mm else "")
    if param not in names:
        return []
    idx, fn = names.index(param), m.group(1)
    ncode, nmasked = L.clean(new)
    out = []
    for c in re.finditer(r"(?<![\w])%s\s*\(" % re.escape(fn), nmasked):
        if re.search(r"\bfun\s+(?:[\w.<>?]+\.)?$", nmasked[max(0, c.start() - 40):c.start()]):
            continue
        close = L.matching(nmasked, c.end() - 1)
        spans = L.split_args(nmasked, ncode, c.end() - 1, close) if close > 0 else []
        named = [x for x in spans if re.match(r"\s*%s\s*=" % re.escape(param), ncode[x[0]:x[1]])]
        arg = named[0] if named else (spans[idx] if idx < len(spans) else None)
        if arg:
            out += [x for x in value_paths(ncode[arg[0]:arg[1]]) if x not in out]
    return out


def function_added_tokens(new, name, added):
    """Tokens of the added lines inside the body of `fun <name>` in [new] (None when it has no block body there)."""
    code, masked = L.clean(new)
    for m in re.finditer(r"\bfun\s+(?:[\w.<>?]+\.)?%s\s*\(" % re.escape(name), masked):
        close = L.matching(masked, m.end() - 1)
        j = close + 1
        while 0 < j < len(masked) and masked[j] not in "{=\n;":
            j += 1
        if close < 0 or j >= len(masked):
            continue
        end = L.matching(masked, j) if masked[j] == "{" else L.line_of(new, j)
        lo, hi = L.line_of(new, m.start()), (L.line_of(new, end) if masked[j] == "{" else end + 1)
        lines = code.splitlines()
        return tokens(DECL.sub(" ", "\n".join(lines[i - 1] for i in range(lo, min(hi, len(lines)) + 1) if i in added)))
    return None


def function_params(old, line):
    """Parameter names of the function enclosing [line] in [old]."""
    code, masked = L.clean(old)
    funs = [m for m in re.finditer(r"\bfun\s+(?:[\w.<>?]+\.)?\w+\s*\(", masked) if L.line_of(old, m.start()) <= line]
    if not funs:
        return set()
    close = L.matching(masked, funs[-1].end() - 1)
    if close < 0:
        return set()
    return set(re.findall(r"(?:^|[,(])\s*(?:vararg\s+)?(\w+)\s*:", code[funs[-1].end() - 1:close]))


def enclosing_fun(old, line):
    funs = [m for m in re.finditer(r"\bfun\s+(?:[\w.<>?]+\.)?(\w+)\s*\(", L.clean(old)[1]) if L.line_of(old, m.start()) <= line]
    return funs[-1].group(1) if funs else None


def is_call_in(literal, name):
    return re.search(r"\b%s\s*\(\s*\)" % re.escape(name), literal) is not None


def report(repo, base, head, out):
    names = L.git(repo, "diff", "--name-only", "--diff-filter=AM", base, head, "--", "app/src/main", "app/src/debug").split()
    per = {}
    for path in sorted(n for n in names if n.endswith(".kt")):
        old, new = L.show(repo, base, path), L.show(repo, head, path)
        if new is None:
            continue
        if old is None:            # a new file (the templates): all of it is added text
            per[path] = (None, new, set(), added_code(new, set(range(1, new.count("\n") + 2))), set())
            continue
        gone, added = changed_lines(repo, base, head, path)
        added_text = added_code(new, added)
        per[path] = (old, new, gone, added_text, added)
    template_text = "\n".join(v[3] for k, v in per.items() if "/templates/" in k)
    label_toks = tokens(template_text)
    template_labels = set(labels_of(template_text))
    for path, (old, new, gone, added_text, added) in per.items():
        if old is None:
            continue
        kept = {}
        for _, lit in string_literals(new):
            kept[lit] = kept.get(lit, 0) + 1
        toks = tokens(added_text)
        all_label_toks = toks | label_toks
        added_labels = set(labels_of(added_text)) | template_labels
        for line, lit in string_literals(old):
            if line not in gone or ("$" not in lit and not labels_of(lit)):
                continue
            if kept.get(lit, 0) > 0:        # the same literal is still in the file: not removed
                kept[lit] -= 1
                continue
            paths = value_paths(lit)
            fn_name = enclosing_fun(old, line)
            fn_toks = function_added_tokens(new, fn_name, added) if fn_name else None
            params = function_params(old, line)
            lost = [p for p in paths if not covered(p.split(".")[-1], fn_toks if fn_toks is not None and p in params else toks)]
            lost_labels = [x for x in labels_of(lit) if x not in added_labels and not covered(x, all_label_toks)]
            for p in lost:
                fn = p.split(".")[-1]
                if is_call_in(lit, fn):
                    lost_labels += [x for x in helper_labels(repo, base, fn) if x not in added_labels and not covered(x, all_label_toks)]
            lost_labels = list(dict.fromkeys(lost_labels))
            lost = [p + ("<-" + "|".join(via) if "." not in p and (via := param_callers(old, new, line, p)) else "") for p in lost]
            if lost or lost_labels:
                where = "%s:%d" % (path.replace(L.PKG, "").replace(L.DEBUG_PKG, "debug/"), line)
                out.write("%s DROPPED %s\n" % (where, ", ".join(lost + [x + "=" for x in lost_labels])))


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
    import tempfile
    d = tempfile.mkdtemp(prefix="dropped-")
    try:
        pkg = os.path.join(d, L.PKG)
        subprocess.run(["git", "init", "-q", d], check=True)

        def commit(name):
            src = os.path.join(HERE, "testdata/dropped", name)
            for f in sorted(os.listdir(src)):      # `templates__Lines.kt.txt` is templates/Lines.kt
                dest = os.path.join(pkg, f[:-len(".kt.txt")].replace("__", "/") + ".kt")
                os.makedirs(os.path.dirname(dest), exist_ok=True)
                shutil.copy(os.path.join(src, f), dest)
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
