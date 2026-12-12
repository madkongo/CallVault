#!/usr/bin/env python3
# Usage:
#   python3 -I tools/vocab/build-vocab.py --cache <dir> --corpus <manifest.json> \
#       --out app/src/main/res/raw/framework_vocabulary.txt --meta <meta.tsv> --report <report.txt>
#   python3 -I tools/vocab/build-vocab.py --fetch-names tools/vocab/first-names.txt
#   python3 -I tools/vocab/build-vocab.py --safelog app/src/main/res/raw/framework_vocabulary.txt \
#       --safelog-out app/src/main/assets/safelog_vocabulary.txt \
#       --hash-out app/src/main/java/com/baba/callvault/utils/safelog/VocabularyHash.kt
"""Builds the framework vocabulary the system report's skeleton keeps (G12-B, BabApps #442, design W3-G12 §3.9).

Mechanical, never hand-picked:
  1. every word token of the Slog/Log/ALOG format-string literals in AOSP frameworks/base, frameworks/av and system/core,
     at android-12.0.0_r1 and the newest tag the app targets (targetSdk 36: android-16.0.0_r4; android-17.0.0_r1 is read
     too, the newest stable tag), in the source folders of the tags the report allows (SPARSE below);
  2. plus word tokens of the system lines (not CallVault's own) of the user reports the project holds (the corpus
     manifest: a JSON list of {"path", "person"}), each line first cut by the rules below. A report token is admitted
     only when it also appears in the AOSP literals, or comes from at least THREE different people. People are counted by
     the manifest's person id: an issue author, a BabApps reporter id; every phone and emulator of the maintainer is one
     person ("maintainer"), and one reporter's several devices are one person;
  3. ASCII only for report tokens; a capitalised report token only when AOSP logs it capitalised (so it is an AOSP
     token already): matching is case-sensitive;
  4. minus a public first-names list (--names): the Title-case form of every name is removed, and an ALL-CAPS form unless AOSP writes it in caps itself,
     even when AOSP logs them (Will, Mark, Grace); lower-case words (will, mark, hope) stay;
  5. minus every token that matches a number, e-mail, host or id rule; lengths 2-40.

The report (--report) lists the AOSP tags and folders read, the counts, the names removed, and every admitted report token
with its number of people, for ONE human look before the vocabulary is committed: a refusal removes a token, never adds
one (pass it with --refuse). The report holds tokens only, never a line of a report. It is written outside the repository.

Network: git over https to android.googlesource.com (sparse, blob-filtered, shallow: only the folders below are fetched),
and for --fetch-names the Wikipedia API and one public list on GitHub. Nothing is sent anywhere.
"""
import argparse, collections, json, os, re, subprocess, sys, urllib.parse, urllib.request

TAGS = ["android-12.0.0_r1", "android-16.0.0_r4", "android-17.0.0_r1"]

# The source folders of the tags SystemLogFilter allows (ALLOWED_TAGS and SYSTEM_TAGS), per repository.
SPARSE = {
    "platform/frameworks/base": [
        "services/core/java/com/android/server/am",
        "services/core/java/com/android/server/wm",
        "services/core/java/com/android/server/notification",
        "services/core/java/com/android/server/power",
        "services/core/java/com/android/server/pm",
        "services/core/java/com/android/server/appop",
        "services/core/java/com/android/server/audio",
        "services/core/java/com/android/server/os",
        "apex/jobscheduler/service/java/com/android/server",
        "core/java/com/android/internal/os",
        "core/jni",
        "cmds/app_process",
        "media/java/android/media",
    ],
    "platform/frameworks/av": [
        "services/audioflinger",
        "services/audiopolicy",
        "media/libaudioclient",
    ],
    "platform/system/core": [
        "debuggerd",
        "logd",
        "libprocessgroup",
        "init",
    ],
}

SOURCE_EXT = (".java", ".kt", ".cpp", ".cc", ".c", ".h")

# A log call whose arguments are read for string literals.
LOG_CALL = re.compile(
    r"\b(?:Slog|Log|Slogf|EventLog)\s*\.\s*(?:v|d|i|w|e|wtf|wtfStack)\s*\(|"
    r"\b(?:ALOG[VDIWEF]|SLOG[VDIWEF]|ALOGW_IF|ALOGE_IF|ALOGV_IF|ALOGI_IF|ALOGD_IF|LOG_ALWAYS_FATAL(?:_IF)?|"
    r"async_safe_format_log|async_safe_fatal|LOG_FATAL(?:_IF)?|PLOG|LOG)\s*\(|"
    # debuggerd's own macros: `_LOG(log, logtype::HEADER, "…")` (tombstone.cpp) and `CB(should_log, "…")`
    # (tombstone_proto_to_text.cpp), which print the DEBUG tag's tombstone lines.
    r"\b(?:_LOG|CB)\s*\("
)
STRING = re.compile(r'"((?:[^"\\\n]|\\.)*)"')
# A format specifier and any letters stuck to it ("%server" is "%s" + "erver", "%dms" is "%d" + "ms"): the stuck part is
# not a word of its own, so it goes with the specifier.
FORMAT_SPEC = re.compile(r"%[-+ #0]*\d*(?:\.\d+)?(?:hh|h|ll|l|z|j|t|L|q)?[a-zA-Z]\w*|\{\d*\}|\\[ntr\\\"']\w*")
WORD = re.compile(r"[A-Za-z][A-Za-z0-9_']*")

# Report lines: logcat threadtime with an optional uid column (SystemLogFilter.HEADER).
LOG_LINE = re.compile(
    r"^\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3}\s+(?:(?:\d{1,10}|[A-Za-z_][A-Za-z0-9_]{0,31})\s+)?\d+\s+\d+\s+[VDIWEFS]\s+(\S.{0,63}?):\s(.*)$"
)
# The cuts a report line's message gets before its words are read (a Python rendering of the export redactor's rules
# that matter for words: anything quoted, any path, URL, e-mail, host, address, number or id is removed whole).
CUTS = [
    re.compile(r'"[^"]*"|\'[^\']*\''),
    re.compile(r"\b[a-z][a-z0-9+.-]*://\S+"),
    re.compile(r"\S+@\S+"),
    re.compile(r"(?:/[^\s/]+)+/?"),
    re.compile(r"\b(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}\b"),
    re.compile(r"\b\d{1,3}(?:\.\d{1,3}){3}\b"),
    re.compile(r"\b[A-Za-z0-9_-]+(?:\.[A-Za-z0-9_-]+){1,}\b"),
    re.compile(r"\[[^\]]*\]|<[^>]*>|\{[^}]*\}"),
    re.compile(r"\b\w*\d\w*\b"),
]


def run(cmd, cwd=None):
    subprocess.run(cmd, cwd=cwd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)


def checkout(cache, repo, tag):
    """A shallow, blob-filtered, sparse checkout of [repo] at [tag]: only SPARSE[repo] is fetched."""
    path = os.path.join(cache, repo.replace("/", "_") + "@" + tag)
    if os.path.isdir(os.path.join(path, ".git")):
        return path
    url = "https://android.googlesource.com/" + repo
    run(["git", "clone", "--quiet", "--filter=blob:none", "--no-checkout", "--depth", "1", "--branch", tag, url, path])
    run(["git", "sparse-checkout", "init", "--cone"], cwd=path)
    run(["git", "sparse-checkout", "set"] + SPARSE[repo], cwd=path)
    run(["git", "checkout", "--quiet"], cwd=path)
    return path


def call_args(text, start):
    """The text of a call's arguments from just after its '(' to the matching ')', strings respected; capped."""
    depth, i, n = 1, start, min(len(text), start + 4000)
    while i < n and depth:
        c = text[i]
        if c == '"':
            j = i + 1
            while j < n and text[j] != '"':
                j += 2 if text[j] == "\\" else 1
            i = j
        elif c == "(":
            depth += 1
        elif c == ")":
            depth -= 1
        i += 1
    return text[start:i]


def literal_words(text):
    out = []
    for m in LOG_CALL.finditer(text):
        for s in STRING.findall(call_args(text, m.end())):
            out += WORD.findall(FORMAT_SPEC.sub(" ", s))
    return [w.strip("'") for w in out]


def aosp_tokens(cache):
    tokens, read = collections.Counter(), []
    for repo in SPARSE:
        for tag in TAGS:
            root = checkout(cache, repo, tag)
            files = 0
            for folder in SPARSE[repo]:
                for d, _, names in os.walk(os.path.join(root, folder)):
                    for name in names:
                        if not name.endswith(SOURCE_EXT) or "/test" in d or "tests" in d.split(os.sep):
                            continue
                        try:
                            with open(os.path.join(d, name), encoding="utf-8", errors="replace") as f:
                                tokens.update(literal_words(f.read()))
                            files += 1
                        except OSError:
                            pass
            read.append(f"{repo}@{tag}: {files} files in {', '.join(SPARSE[repo])}")
    return tokens, read


def report_tokens(manifest):
    """token -> set of people, from the system lines (tag not CV:) of each report in the manifest."""
    people = collections.defaultdict(set)
    files = 0
    for entry in json.load(open(manifest)):
        try:
            with open(entry["path"], encoding="utf-8", errors="replace") as f:
                lines = f.read().splitlines()
        except OSError:
            continue
        files += 1
        for line in lines:
            m = LOG_LINE.match(line)
            if not m or m.group(1).startswith("CV:"):
                continue
            message = m.group(2)
            for cut in CUTS:
                message = cut.sub(" ", message)
            for w in WORD.findall(message):
                w = w.strip("'")
                people[w].add(entry["person"])
    return people, files


def bad(token):
    """A token no vocabulary may hold: non-ASCII, too short or long, a number, an id or hex run, an e-mail or a host."""
    if not token.isascii() or not (2 <= len(token) <= 40):
        return True
    if not token[0].isalpha():
        return True
    if re.search(r"\d{4,}", token) or re.fullmatch(r"[0-9a-fA-F]{8,}", token):
        return True
    return "@" in token or "." in token


def is_capitalised(token):
    return token[0].isupper()


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--cache")
    p.add_argument("--corpus")
    p.add_argument("--out")
    p.add_argument("--meta")
    p.add_argument("--report")
    p.add_argument("--names", default=os.path.join(os.path.dirname(os.path.abspath(__file__)), "first-names.txt"))
    p.add_argument("--refuse", action="append", default=[], help="a report token the human look refused (repeatable)")
    p.add_argument("--fetch-names", help="write the first-names list to this path and stop")
    p.add_argument("--fetch-surnames", help="write the Indian, Hebrew/Israeli and Latin-American surnames list to this path and stop")
    p.add_argument("--safelog", help="the framework vocabulary to filter into the safe-log vocabulary, then stop")
    p.add_argument("--safelog-out")
    p.add_argument("--hash-out")
    a = p.parse_args()
    if a.fetch_names:
        return fetch_names(a.fetch_names)
    if a.fetch_surnames:
        return fetch_surnames(a.fetch_surnames)
    if a.safelog:
        return safelog(a.safelog, a.safelog_out, a.hash_out, a.names)

    names = load_names(a.names)
    aosp, read = aosp_tokens(a.cache)
    aosp_set = {t for t in aosp if not bad(t)}
    people, report_files = report_tokens(a.corpus)

    named_out = set()
    caps_kept = set()
    vocab = {}
    for t in sorted(aosp_set):
        # A Title-case name is always removed. An ALL-CAPS form only when AOSP's own literals never write it in caps
        # (round 3). Said plainly (round 4, review R3-L2): every token here IS an AOSP literal token, so this rule never
        # removes an ALL-CAPS token; in effect ALL-CAPS names stay, like the lower-case ones (design revision 5).
        if is_capitalised(t) and t in names and not t.isupper():
            named_out.add(t)
            continue
        if t.isupper() and len(t) > 1 and t in names:
            caps_kept.add(t)
        vocab[t] = ("aosp", 0)
    admitted = {}
    for t, who in people.items():
        if t in vocab or t in aosp_set or bad(t) or t in a.refuse:
            continue
        # A capitalised token is admitted only through AOSP's own literals (case-sensitive); report tokens are lower case.
        if is_capitalised(t):
            continue
        if len(who) >= 3:
            admitted[t] = len(who)
            vocab[t] = ("report", len(who))

    os.makedirs(os.path.dirname(os.path.abspath(a.out)), exist_ok=True)
    with open(a.out, "w") as f:
        f.write("# Framework vocabulary for the system report's skeleton (G12-B, BabApps #442). Built by\n")
        f.write("# tools/vocab/build-vocab.py; never edited by hand. One word per line, case-sensitive.\n")
        for t in sorted(vocab):
            f.write(t + "\n")
    with open(a.meta, "w") as f:
        # The build's inputs and counts, so a test can show the file is what this script makes from these tags.
        f.write("# tags: " + " ".join(TAGS) + "\n")
        f.write("# repos: " + " ".join(SPARSE) + "\n")
        f.write(f"# counts: aosp={len(aosp_set) - len(named_out)} report={len(admitted)} names_removed={len(named_out)} "
                f"refused={len(a.refuse)} size={len(vocab)}\n")
        f.write("token\tsource\tpeople\taosp_capitalised\n")
        for t in sorted(vocab):
            src, n = vocab[t]
            f.write(f"{t}\t{src}\t{n}\t{'yes' if is_capitalised(t) and t in aosp_set else 'no'}\n")
    with open(a.report, "w") as f:
        f.write("G12-B vocabulary build: admitted tokens for the one human look (BabApps #442)\n")
        f.write("Private: built from user reports. Tokens only, never report text. Do not paste elsewhere.\n\n")
        f.write("AOSP read:\n" + "".join(f"  {r}\n" for r in read))
        f.write(f"\nCounts: AOSP tokens {len(aosp_set)} (after the token rules); report files read {report_files}; "
                f"report tokens seen {len(people)}; report tokens admitted (3+ people, not already AOSP) {len(admitted)}; "
                f"capitalised names removed {len(named_out)}; refused {len(a.refuse)}; vocabulary size {len(vocab)}.\n")
        f.write("\nCapitalised names removed from the AOSP tokens:\n  " + ", ".join(sorted(named_out)) + "\n")
        f.write("\nALL-CAPS forms of listed names kept because AOSP writes them in caps itself (re-admitted in round 3). "
                "The rule never removes an ALL-CAPS token, since every vocabulary token is an AOSP literal; ALL-CAPS names stay, "
                "like lower-case ones (design revision 5):\n  "
                + ", ".join(sorted(caps_kept)) + "\n")
        f.write("\nReport tokens admitted (token  people):\n")
        for t in sorted(admitted):
            f.write(f"  {t}  {admitted[t]}\n")
    print(f"vocabulary {len(vocab)} words ({len(aosp_set) - len(named_out)} AOSP, {len(admitted)} from reports); report at {a.report}")


HERE = os.path.dirname(os.path.abspath(__file__))
SAFELOG_LISTS = ["surnames.txt", "surnames-world.txt", "relations.txt"]


def load_folded(path):
    """Every listed token, lower-cased (comments and blank lines skipped)."""
    with open(path, encoding="utf-8") as f:
        return {l.strip().lower() for l in f if l.strip() and not l.startswith("#")}


def safelog(vocab_path, out_path, hash_path, names_path):
    """The safe-log vocabulary (BabApps #484, design W3-G12B2 §1.2, security M4 + R2-M2): the framework vocabulary minus
    every token found in the given-names list, the surnames list or the relationship list, matched CASE-INSENSITIVELY
    (so `will`, `mark` and `Bank` go too). Writes the asset and the Kotlin constant holding its SHA-256, which
    Vocabulary.fromAsset checks. Offline: it reads only files in the repository."""
    import hashlib
    removed = load_folded(names_path)
    for name in SAFELOG_LISTS:
        removed |= load_folded(os.path.join(HERE, name))
    with open(vocab_path, encoding="utf-8") as f:
        words = [l.strip() for l in f if l.strip() and not l.startswith("#")]
    kept = sorted(w for w in words if w.lower() not in removed)
    body = ("# Safe-log vocabulary (BabApps #484): the framework vocabulary minus the given-names, surnames and\n"
            "# relationship lists, case-insensitively. Built by tools/vocab/build-vocab.py --safelog; never edited by hand.\n"
            + "".join(w + "\n" for w in kept))
    data = body.encode("utf-8")
    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    with open(out_path, "wb") as f:
        f.write(data)
    digest = hashlib.sha256(data).hexdigest()
    header = open(os.path.join(HERE, "..", "..", "app", "src", "main", "java", "com", "baba", "callvault", "utils", "SaltedKey.kt"),
                  encoding="utf-8").read().split("\n")[:7]
    with open(hash_path, "w", encoding="utf-8") as f:
        f.write("\n".join(header) + "\n\npackage com.baba.callvault.utils.safelog\n\n")
        f.write("/** GENERATED by tools/vocab/build-vocab.py --safelog: the SHA-256 of assets/safelog_vocabulary.txt. */\n")
        f.write("internal object VocabularyHash {\n    const val SHA256 = \"" + digest + "\"\n}\n")
    print(f"safe-log vocabulary {len(kept)} words ({len(words) - len(kept)} removed); sha256 {digest}")


def load_names(path):
    """The capitalised forms of every listed name, Title and ALL-CAPS (`Will`, `WILL`, `MEL`), never the lower case `will`."""
    out = set()
    with open(path, encoding="utf-8") as f:
        for line in f:
            n = line.strip()
            if n and not n.startswith("#") and n.isascii() and n.isalpha():
                out.add(n.capitalize())
                out.add(n.upper())
    return out


# The public first-names lists: US/UK English (a public-domain list of US first names), and the Wikipedia categories of
# given names in English, Hebrew, Arabic and Russian (titles, transliterated to Latin by Wikipedia's own naming).
NAME_LIST_URL = "https://raw.githubusercontent.com/dominictarr/random-name/master/first-names.txt"
WIKI_CATEGORIES = [
    "Category:English-language given names", "Category:English masculine given names", "Category:English feminine given names",
    "Category:Hebrew-language given names", "Category:Hebrew masculine given names", "Category:Hebrew feminine given names",
    "Category:Arabic-language given names", "Category:Arabic-language masculine given names",
    "Category:Arabic-language feminine given names",
    "Category:Russian masculine given names", "Category:Russian feminine given names",
]


def http_get(url, tries=6):
    """GET with a generic agent and a polite back-off on 429/503 (the Wikipedia API asks for it)."""
    import time, urllib.error
    for attempt in range(tries):
        req = urllib.request.Request(url, headers={"User-Agent": "vocab-build-script/1.0 (python urllib)"})
        try:
            with urllib.request.urlopen(req, timeout=60) as r:
                return r.read().decode("utf-8", "replace")
        except urllib.error.HTTPError as e:
            if e.code not in (429, 503) or attempt == tries - 1:
                raise
            time.sleep(min(60, int(e.headers.get("Retry-After") or 0) or 5 * (attempt + 1)))
    raise RuntimeError("unreachable")


def fetch_names(path):
    names = set(n.strip() for n in http_get(NAME_LIST_URL).splitlines() if n.strip())
    per_source = {NAME_LIST_URL: len(names)}
    for cat in WIKI_CATEGORIES:
        got, cont = 0, None
        while True:
            q = {"action": "query", "list": "categorymembers", "cmtitle": cat, "cmlimit": "500", "cmtype": "page", "format": "json"}
            if cont:
                q["cmcontinue"] = cont
            d = json.loads(http_get("https://en.wikipedia.org/w/api.php?" + urllib.parse.urlencode(q)))
            __import__("time").sleep(1)
            for m in d.get("query", {}).get("categorymembers", []):
                title = re.sub(r"\s*\(.*\)$", "", m["title"]).strip()
                if re.fullmatch(r"[A-Za-z]{2,20}", title):
                    names.add(title)
                    got += 1
            cont = d.get("continue", {}).get("cmcontinue")
            if not cont:
                break
        per_source[cat] = got
    with open(path, "w") as f:
        f.write("# Public first-names list for tools/vocab/build-vocab.py (G12-B, BabApps #442): capitalised forms are removed\n")
        f.write("# from the framework vocabulary. Sources and the names each gave (before de-duplication):\n")
        for src, n in per_source.items():
            f.write(f"#   {src}: {n}\n")
        for n in sorted(names, key=str.lower):
            f.write(n + "\n")
    print(f"{len(names)} names written to {path}")


# Surnames of the people a call recorder's users call (BabApps #484, F0b): India, Israel (Latin script) and Latin America
# (the Spanish- and Portuguese-language surnames of Mexico, Central and South America), from Wikipedia's own surname
# categories. A page title is the surname, with "(surname)" cut off. Adding a name only ever removes words.
SURNAME_CATEGORIES = [
    "Category:Surnames of Indian origin", "Category:Hebrew-language surnames", "Category:Yiddish-language surnames",
    "Category:Arabic-language surnames", "Category:Spanish-language surnames", "Category:Portuguese-language surnames",
]


def fetch_surnames(path):
    names, per_source = set(), {}
    for cat in SURNAME_CATEGORIES:
        got, cont = 0, None
        while True:
            q = {"action": "query", "list": "categorymembers", "cmtitle": cat, "cmlimit": "500", "cmtype": "page", "format": "json"}
            if cont:
                q["cmcontinue"] = cont
            d = json.loads(http_get("https://en.wikipedia.org/w/api.php?" + urllib.parse.urlencode(q)))
            __import__("time").sleep(1)
            for m in d.get("query", {}).get("categorymembers", []):
                title = re.sub(r"\s*\(.*\)$", "", m["title"]).strip()
                if re.fullmatch(r"[A-Za-z]{2,20}", title):
                    names.add(title)
                    got += 1
            cont = d.get("continue", {}).get("cmcontinue")
            if not cont:
                break
        per_source[cat] = got
    with open(path, "w") as f:
        f.write("# Surnames for tools/vocab/build-vocab.py --safelog (BabApps #484, F0b): common Indian, Israeli (Latin script) and\n")
        f.write("# Latin-American surnames, from the Wikipedia categories below (fetched by --fetch-surnames, never by hand).\n")
        f.write("# Every listed token is removed from the safe-log vocabulary, case-insensitively. Names each source gave:\n")
        for src, n in per_source.items():
            f.write(f"#   https://en.wikipedia.org/wiki/{src.replace(' ', '_')}: {n}\n")
        for n in sorted(names, key=str.lower):
            f.write(n + "\n")
    print(f"{len(names)} surnames written to {path}")


if __name__ == "__main__":
    sys.exit(main())
