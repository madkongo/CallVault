package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G-4, scan half (BabApps #402): AlwaysOnLogPrivacyTest proves what the redactor removes; a contact name written on its
 * own cannot be found by pattern, so this scan stops it at the call. A string passed to an always-on sink may not
 * interpolate an exception message or a value named like a person, a number, a network or a place unless the value is
 * wrapped in CallEndLog.describe(e) or safeName(x). Ratchet per file; a value that is really an enum or a constant is a
 * baseline line with that reason.
 *
 * G12-B (BabApps #442, design W3-G12 §3.3 and the G14 carry):
 * - the always-on sinks include DriveCopyJournal.record and every local `journal(...)` wrapper (each one in the app
 *   forwards to DriveCopyJournal or TransportTimeline), so a recording name in the Drive journal is caught at the call;
 * - a class name (`x.javaClass.simpleName`, `X::class.simpleName`) names code, not a person, and is not flagged;
 * - [IdentifierScanner] (security L9): no network, device or host identifier in ANY log call, the debug log included;
 * - [MeasurementScanner] (security L7): a value right after a measurement key (`size=`, `count=`, `…Ms=`) or before a
 *   unit escapes the redactor's number rule, so it must itself be a measurement.
 */
class AlwaysOnLogScanGuardTest {

    private companion object {
        /** The per-site allowlist ratchet when round 3 switched it on (418 sites); BabApps #484 brings it to 0. */
        const val ALLOWLIST_CEILING = 418

        /**
         * The always-on sinks. `journal(` and `timeline(` are local wrappers (every one in the app forwards to
         * DriveCopyJournal, TransportTimeline or UsbDebuggingEvents); a declaration (`fun journal(`) carries no template.
         */
        const val ALWAYS_ON_SINKS =
            """CallEndLog\.record|TransportTimeline\.\w+|UsbDebuggingEvents\.record|SetupJournal\.record|DriveCopyJournal\.record|(?<![.\w])(?:journal|timeline)"""
        val interpolation = Regex("""\$\{([^}]*)\}|\$([A-Za-z_]\w*)""")

        /** A class name, which names code, never a person: `t.javaClass.simpleName`, `Foo::class.simpleName`. */
        val className = Regex("""(?:\.javaClass|::class(?:\.java)?)\??\.simpleName\s*$""")

        /**
         * Helpers whose answer names no person, checked by reading them: DriveDiagnostics (a salted folder key, the grant
         * state, memory, the network, the copier's exit records); a thread's name and our own process name, both set by code.
         */
        val knownSafe = Regex("""^DriveDiagnostics\.(?:uriTag|permission|memory|network|copierExits)\(|^thread\.name$|^Application\.getProcessName\(\)$""")

        /** Every template interpolation reaching a sink matched by [sink], with its offset: direct, or through a local val. */
        fun interpolations(src: String, sink: Regex): Pair<Cleaned, List<Pair<Int, String>>> {
            val cl = GuardKit.clean(src)
            val fns = GuardKit.functions(cl)
            val out = mutableListOf<Pair<Int, String>>()
            for (m in sink.findAll(cl.masked)) {
                val open = m.range.last
                val close = GuardKit.matching(cl.masked, open)
                if (close < 0) continue
                for ((at, text) in templates(cl, fns, open, close)) {
                    for (i in interpolation.findAll(text)) out += (at + i.range.first) to i.groupValues[1].ifEmpty { i.groupValues[2] }
                }
            }
            return cl to out
        }

        /** The call's own arguments, plus a line built in a local val and passed by name (same function). */
        fun templates(cl: Cleaned, fns: List<Fn>, open: Int, close: Int): List<Pair<Int, String>> =
            listOf(open to cl.code.substring(open, close)) + GuardKit.localTemplates(cl, fns, open, cl.masked.substring(open, close))
    }

    /**
     * G12-B rounds 2-3 (reviews S-M3, S R2-M1, G R2-M3): an ALLOWLIST that proves the WHOLE value. Every argument of an
     * always-on sink (after the context) is one expression, and it passes only when it is entirely one of:
     * - a string literal whose every `$x` / `${…}` is itself safe; a number, Boolean or null literal;
     * - `a ?: b`, `if (…) a else b`, `a + b` (string or number) with EVERY operand safe, checked recursively;
     * - a comparison, `&&`, `||`, `!x`, `in`, `is` (a Boolean), or `-`, `*`, `/`, `%` (a number) at the top level;
     * - exactly one call of `safeName(…)`, `failureClass(…)`, `describe(…)`, `SaltedKey.render(…)`, a DriveDiagnostics
     *   helper, a clock or pid read; or a chain ending in `.javaClass.simpleName`, `::class.simpleName`, `.size`, `.length`,
     *   `.ordinal`, `.count()`, `.toInt()`, `.toLong()`, `.isEmpty()`, `.isNotEmpty()`; `.format(…)` of a safe literal
     *   with safe arguments;
     * - a name: a parameter of the enclosing function typed as a number, Boolean or one of the app's enums; a local
     *   `val`/`var` of the enclosing function whose declared type is one of those, or whose initializer AND every later
     *   assignment are safe (one-function dataflow); a `journal`/`timeline` wrapper's own parameter; a property of the
     *   file declared with such a type or a literal;
     * - an entry of [SAFE_LOG_VALUES], each with the reason it holds no person.
     * Anything else, `when`, a lambda, `listOf`, `joinToString`, `substring`, a bare `$e`/`$it`/`$file`/`$rec`,
     * `toString()`, `.message`, fails: what the scanner does not recognise is unsafe (fail closed).
     *
     * A text heuristic, not a type checker. The sites found when it was switched on are fingerprinted one by one in
     * guard-sites/AlwaysOnLogAllowlist.tsv (file + normalised expression): a new or changed expression fails, a fixed one
     * must leave the file. BabApps #484 sweeps them to 0.
     */
    object Scanner {
        private val sink = Regex("""(?<!fun )(?:\b(?:CallEndLog\.record|TransportTimeline\.\w+|UsbDebuggingEvents\.record|SetupJournal\.record|DriveCopyJournal\.record)|(?<![\w])(?:\w+\.)?(?:journal|timeline))\s*\(""")
        private val contextArg = Regex("""^(?:context|ctx|app|appContext|applicationContext|this|it\.context|requireContext\(\)|context\.applicationContext|this@\w+)$""")
        private val namedArg = Regex("""^[A-Za-z_]\w*\s*=(?!=)""")
        private val badName = Regex("""^(?:e|it|t|file|rec|entry|error|ex|throwable)$""")
        private val badAnywhere = Regex("""\.toString\(\)|\.message\b|\.localizedMessage\b|\.stackTraceToString\(""")
        private val numberLiteral = Regex("""^-?\d+(?:\.\d+)?[LuUfF]?$|^0x[0-9a-fA-F]+L?$""")
        private val identifier = Regex("""^[A-Za-z_]\w*$""")
        private val safeWholeCall = Regex(
            """^(?:(?:com\.baba\.callvault\.system\.diagnostics\.)?CallEndLog\.)?(?:safeName|failureClass)\(|^(?:com\.baba\.callvault\.system\.diagnostics\.)?CallEndLog\.describe\(|^SaltedKey\.render\(|^DriveDiagnostics\.(?:uriTag|permission|memory|network|copierExits)\(""",
        )
        private val safeExact = setOf(
            "SystemClock.elapsedRealtime()", "System.currentTimeMillis()", "Process.myPid()", "Process.myUid()",
            "android.os.Process.myPid()", "android.os.Process.myUid()", "android.os.SystemClock.elapsedRealtime()",
        )
        private val safeSelectors = setOf("size", "length", "ordinal", "count()", "toInt()", "toLong()", "isEmpty()", "isNotEmpty()", "isBlank()", "isNotBlank()")
        private val numberTypes = setOf("Int", "Long", "Boolean", "Double", "Float", "Short", "Byte", "UInt", "ULong")
        private val booleanOps = listOf(" == ", " != ", " <= ", " >= ", " < ", " > ", " && ", " || ", " !in ", " in ", " is ", " !is ")
        private val numberOps = listOf(" - ", " * ", " / ", " % ")

        /** The app's enum classes: a value of one is a constant name, never a person. */
        private val enums: Set<String> by lazy {
            GuardKit.mainSources().flatMap { (_, s) -> Regex("""\benum class (\w+)""").findAll(s).map { it.groupValues[1] }.toList() }.toSet()
        }

        /** One unproven argument: where, and its normalised text (the per-site fingerprint). */
        data class Site(val line: Int, val text: String, val expr: String)

        private class Ctx(val code: String, val fn: Fn?, val enums: Set<String>, val wrapperParams: Set<String>)

        fun scan(src: String): List<Hit> = sites(src).map { Hit(it.line, it.text) }

        fun sites(src: String): List<Site> {
            val cl = GuardKit.clean(src)
            val fns = GuardKit.functions(cl)
            val known = enums + Regex("""\benum class (\w+)""").findAll(src).map { it.groupValues[1] }
            val out = mutableListOf<Site>()
            for (m in sink.findAll(cl.masked)) {
                val open = m.range.last
                val close = GuardKit.matching(cl.masked, open)
                if (close < 0) continue
                val fn = fns.filter { open in it.bodyStart..it.bodyEnd }.minByOrNull { it.bodyEnd - it.bodyStart }
                val ctx = Ctx(cl.code, fn, known, wrapperParams(cl, fn))
                val args = splitTop(cl.masked.substring(open + 1, close), ",")
                for ((k, r) in args.withIndex()) {
                    val start = open + 1 + r.first
                    val expr = cl.code.substring(start, open + 1 + r.last + 1).trim()
                    if (k == 0 && args.size > 1 && contextArg.matches(expr)) continue
                    if (namedArg.containsMatchIn(expr) && expr.startsWith("fromCopier")) continue
                    if (!safe(expr, ctx, 0)) {
                        val at = start + (cl.code.substring(start).length - cl.code.substring(start).trimStart().length)
                        val hit = cl.hit(at)
                        out += Site(hit.line, hit.text, expr.replace(Regex("""\s+"""), " "))
                    }
                }
            }
            return out
        }

        /** Inside a `journal` or `timeline` wrapper, its own parameters: every call to the wrapper is scanned itself. */
        private fun wrapperParams(cl: Cleaned, fn: Fn?): Set<String> {
            if (fn == null || (fn.name != "journal" && fn.name != "timeline")) return emptySet()
            return paramsOf(cl.code, fn).keys
        }

        /** Parameter name -> type of [fn], read from its declaration. */
        private fun paramsOf(code: String, fn: Fn): Map<String, String> {
            val decl = Regex("""fun\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?${Regex.escape(fn.name)}\s*\(([^)]*)\)""")
                .findAll(code.substring(0, minOf(code.length, fn.bodyStart + 1))).lastOrNull() ?: return emptyMap()
            return Regex("""(\w+)\s*:\s*([\w.]+)""").findAll(decl.groupValues[1]).associate { it.groupValues[1] to it.groupValues[2] }
        }

        private fun safe(raw: String, ctx: Ctx, depth: Int): Boolean {
            if (depth > MAX_DEPTH) return false
            val e = stripParens(raw.trim())
            if (e.isEmpty()) return false
            if (e in SAFE_LOG_VALUES) return true
            if (badName.matches(e) || badAnywhere.containsMatchIn(e)) return false
            if (numberLiteral.matches(e) || e == "true" || e == "false" || e == "null") return true
            val m = GuardKit.clean(e).masked
            splitTopOp(e, m, " ?: ")?.let { parts -> return parts.all { safe(it, ctx, depth + 1) } }
            ifElse(e, m)?.let { (a, b) -> return safe(a, ctx, depth + 1) && safe(b, ctx, depth + 1) }
            if (e.startsWith("when") || e.startsWith("try") || m.contains("->") || m.contains("{")) return false
            if (booleanOps.any { topLevelIndex(m, it) >= 0 } || (e.startsWith("!") && !e.startsWith("!!"))) return true
            splitTopOp(e, m, " + ")?.let { parts -> return parts.all { safe(it, ctx, depth + 1) } }
            if (numberOps.any { topLevelIndex(m, it) >= 0 }) return true
            if (e.startsWith("\"")) return isWholeString(m) && interpolationsOf(e).all { safe(it, ctx, depth + 1) }
            if (e in safeExact) return true
            if (safeWholeCall.containsMatchIn(e) && isOneCall(m)) return true
            val sel = lastSelector(e, m)
            if (sel != null) {
                val (receiver, selector) = sel
                if (selector == "simpleName" && (receiver.endsWith("javaClass") || receiver.endsWith("::class") || receiver.endsWith("::class.java"))) return true
                if (selector in safeSelectors) return true
                if (selector.startsWith("format(") && receiver.startsWith("\"")) {
                    return safe(receiver, ctx, depth + 1) && formatArgs(selector).all { safe(it, ctx, depth + 1) }
                }
                if ((selector == "name" || selector == "ordinal") && identifier.matches(receiver)) return typeOf(receiver, ctx)?.let { it in ctx.enums } == true
                if (identifier.matches(selector) && Regex("""^[A-Za-z_][\w.?]*$""").matches(receiver)) return typedSafe(selector, ctx, fileOnly = true)
                return false
            }
            if (e.startsWith("String.format(") && isOneCall(m)) {
                return formatArgs(e.removePrefix("String.")).all { safe(it, ctx, depth + 1) }
            }
            if (identifier.matches(e)) return identifierSafe(e, ctx, depth)
            return false
        }

        private fun identifierSafe(name: String, ctx: Ctx, depth: Int): Boolean {
            if (name in ctx.wrapperParams) return true
            val fn = ctx.fn
            if (fn != null) {
                paramsOf(ctx.code, fn)[name]?.let { return isSafeType(it, ctx.enums) }
                val body = ctx.code.substring(fn.bodyStart, minOf(ctx.code.length, fn.bodyEnd + 1))
                val decl = Regex("""\b(?:val|var)\s+${Regex.escape(name)}\b\s*(?::\s*([\w.]+)\??)?\s*(=\s*(.*))?""").find(body)
                if (decl != null) {
                    decl.groupValues[1].takeIf { it.isNotEmpty() }?.let { if (isSafeType(it, ctx.enums)) return true }
                    val assigned = listOfNotNull(decl.groups[3]?.value) +
                        Regex("""(?<![\w.])${Regex.escape(name)}\s*=(?!=)\s*(.*)""").findAll(body).map { it.groupValues[1] }.toList()
                    if (assigned.isEmpty()) return false
                    return assigned.all { a -> balanced(a) && safe(a.trim().removeSuffix(";"), ctx, depth + 1) }
                }
            }
            return typedSafe(name, ctx, fileOnly = false)
        }

        /** A property or constant of the file declared with a safe type or as a literal. */
        private fun typedSafe(name: String, ctx: Ctx, fileOnly: Boolean): Boolean {
            val typed = Regex("""\b(?:val|var)\s+${Regex.escape(name)}\s*:\s*([\w.]+)\??""").find(ctx.code)
            if (typed != null) return isSafeType(typed.groupValues[1], ctx.enums)
            val const = Regex("""\bconst\s+val\s+${Regex.escape(name)}\s*=\s*(.+)""").find(ctx.code)?.groupValues?.get(1)?.trim()
            if (const != null) return numberLiteral.matches(const) || Regex(""""[^"$]*"""").matches(const)
            return false
        }

        private fun typeOf(name: String, ctx: Ctx): String? {
            ctx.fn?.let { fn -> paramsOf(ctx.code, fn)[name]?.let { return it.substringAfterLast('.') } }
            return Regex("""\b(?:val|var)\s+${Regex.escape(name)}\s*:\s*([\w.]+)""").find(ctx.code)?.groupValues?.get(1)?.substringAfterLast('.')
        }

        private fun isSafeType(type: String, enums: Set<String>) = type.substringAfterLast('.').let { it in numberTypes || it in enums }

        private fun balanced(s: String): Boolean {
            var d = 0
            for (c in GuardKit.clean(s).masked) when (c) { '(', '[', '{' -> d++; ')', ']', '}' -> d-- }
            return d == 0
        }

        private fun stripParens(e: String): String {
            var s = e
            while (s.startsWith("(") && s.endsWith(")")) {
                val m = GuardKit.clean(s).masked
                if (GuardKit.matching(m, 0) != s.length - 1) break
                s = s.substring(1, s.length - 1).trim()
            }
            return s
        }

        /** The index of [op] in [masked] outside every bracket and string, or -1. */
        private fun topLevelIndex(masked: String, op: String): Int {
            var d = 0
            var i = 0
            while (i < masked.length) {
                when (masked[i]) {
                    '(', '[', '{' -> d++
                    ')', ']', '}' -> d--
                }
                if (d == 0 && masked.startsWith(op, i)) return i
                i++
            }
            return -1
        }

        /** [e] split at every top-level [op], or null when there is none. */
        private fun splitTopOp(e: String, masked: String, op: String): List<String>? {
            val parts = mutableListOf<String>()
            var d = 0
            var from = 0
            var i = 0
            while (i < masked.length) {
                when (masked[i]) {
                    '(', '[', '{' -> d++
                    ')', ']', '}' -> d--
                }
                if (d == 0 && masked.startsWith(op, i)) {
                    parts += e.substring(from, i)
                    i += op.length
                    from = i
                    continue
                }
                i++
            }
            if (parts.isEmpty()) return null
            parts += e.substring(from)
            return parts
        }

        private fun splitTop(masked: String, sep: String): List<IntRange> {
            val out = mutableListOf<IntRange>()
            var d = 0
            var from = 0
            for (i in masked.indices) {
                when (masked[i]) {
                    '(', '[', '{' -> d++
                    ')', ']', '}' -> d--
                }
                if (d == 0 && masked.startsWith(sep, i)) {
                    out += from until i
                    from = i + sep.length
                }
            }
            out += from until masked.length
            return out.filter { it.last >= it.first && masked.substring(it.first, it.last + 1).isNotBlank() }
        }

        /** `if (c) a else b` at the top level: (a, b), or null. */
        private fun ifElse(e: String, masked: String): Pair<String, String>? {
            if (!e.startsWith("if")) return null
            val open = masked.indexOf('(')
            if (open < 0) return null
            val close = GuardKit.matching(masked, open)
            if (close < 0) return null
            val rest = masked.substring(close + 1)
            val elseAt = topLevelIndex(rest, " else ")
            if (elseAt < 0) return null
            return e.substring(close + 1, close + 1 + elseAt).trim() to e.substring(close + 1 + elseAt + " else ".length).trim()
        }

        /** Whether [masked] is one string literal from first to last character. */
        private fun isWholeString(masked: String): Boolean {
            if (!masked.startsWith("\"") || !masked.endsWith("\"") || masked.length < 2) return false
            val inner = masked.substring(1, masked.length - 1)
            return !inner.contains('"')
        }

        /** Whether [masked] is a single call `name(…)` (or `a.b(…)`) whose parentheses close at the end. */
        private fun isOneCall(masked: String): Boolean {
            val open = masked.indexOf('(')
            return open > 0 && GuardKit.matching(masked, open) == masked.length - 1
        }

        /** (receiver, last selector) of a chain `a.b.c` / `a?.b(…)`, split at its last top-level `.`; null when none. */
        private fun lastSelector(e: String, masked: String): Pair<String, String>? {
            var d = 0
            var last = -1
            for (i in masked.indices) {
                when (masked[i]) {
                    '(', '[', '{' -> d++
                    ')', ']', '}' -> d--
                    '.' -> if (d == 0 && !(i > 0 && masked[i - 1].isDigit() && i + 1 < masked.length && masked[i + 1].isDigit())) last = i
                }
            }
            if (last <= 0) return null
            val receiver = e.substring(0, last).removeSuffix("?").trim()
            return receiver to e.substring(last + 1).trim()
        }

        /** The arguments of `format(…)`. */
        private fun formatArgs(call: String): List<String> {
            val masked = GuardKit.clean(call).masked
            val open = masked.indexOf('(')
            val close = GuardKit.matching(masked, open)
            if (open < 0 || close < 0) return listOf("?unparsed")
            val inner = call.substring(open + 1, close)
            return splitTop(masked.substring(open + 1, close), ",").map { inner.substring(it.first, it.last + 1).trim() }
        }

        /** The `$x` and `${…}` expressions of a string literal, nested braces followed. */
        private fun interpolationsOf(s: String): List<String> {
            val out = mutableListOf<String>()
            var i = 0
            while (i < s.length) {
                if (s[i] == '\\') { i += 2; continue }
                if (s[i] == '$' && i + 1 < s.length) {
                    if (s[i + 1] == '{') {
                        var d = 1
                        var k = i + 2
                        while (k < s.length && d > 0) {
                            if (s[k] == '{') d++ else if (s[k] == '}') d--
                            k++
                        }
                        out += s.substring(i + 2, k - 1)
                        i = k
                        continue
                    }
                    val m = Regex("""^[A-Za-z_]\w*""").find(s.substring(i + 1))
                    if (m != null) { out += m.value; i += 1 + m.value.length; continue }
                }
                i++
            }
            return out
        }

        private const val MAX_DEPTH = 12

        /**
         * Expressions checked by reading where they come from: each holds no person. Keep this short; a new entry needs
         * the reason a reviewer can check.
         */
        val SAFE_LOG_VALUES: Map<String, String> = mapOf(
            "thread.name" to "a thread's name, set by code (main, DefaultDispatcher-worker-1), never user data",
            "Application.getProcessName()" to "our own process name (com.baba.callvault[:drive])",
            "workerStopReason()" to "WorkManager's stop reason, an Int code",
            "msg.what" to "a Message's what, an Int code of DriveCopyProtocol",
            "ConnectPortFinder.lastOutcome" to "an enum-like outcome label built from constants in ConnectPortFinder",
        )
    }

    /** Security L9: any log call, AppLogger (the debug log, the recorder's ring) included. */
    object IdentifierScanner {
        private val sink = Regex("""\b(?:AppLogger\.[vdiwe]|$ALWAYS_ON_SINKS)\s*\(""")
        private val identifier = Regex("""(?i)ssid|bssid|\.mac\b|macaddr|devicename|hostname|btname|alias""")

        fun scan(src: String): List<Hit> {
            val (cl, found) = interpolations(src, sink)
            return found.filter { (_, expr) -> !expr.contains("SaltedKey.render(") && identifier.containsMatchIn(expr) }
                .map { cl.hit(it.first) }.distinctBy { it.line to it.text }
        }
    }

    /**
     * Security L7: the redactor keeps the digits right after a measurement key and before a unit (LogRedaction
     * MEASUREMENT_KEYS / MEASUREMENT_UNITS), so an interpolated phone number there would pass it. The value placed there must
     * be named as a measurement, or be arithmetic, `.size`, `.length` or `.count()`.
     */
    object MeasurementScanner {
        private val sink = Regex("""\b(?:$ALWAYS_ON_SINKS)\s*\(""")
        private const val KEY =
            """(?:(?<![A-Za-z0-9])(?i:ms|millis|bytes|size|elapsed|pid|uid|version|length|duration|delay|timeout|count|frames|samples)""" +
                """|[a-z0-9](?:Ms|Millis|Bytes|Size|Elapsed|Pid|Uid|Version|Length|Duration|Delay|Timeout|Count|Frames|Samples))"""
        /** A `${...}` or a `$name` (possessive: a Kotlin identifier is never cut short, so `$failureClass)` has no unit `s`). */
        private const val VALUE = """(?:\$\{([^}]*)\}|\$([A-Za-z_]\w*+))"""
        private val afterKey = Regex("""$KEY[=:]\s?$VALUE""")
        /** A unit after a space, or stuck to a `${...}` (`${size}B`); a unit stuck to `$name` would be part of the name. */
        private val beforeUnit = Regex(
            """(?:\$\{([^}]*)\}(?:\s?(?:frames|samples|bytes|ms|Hz|kHz|KB|MB|GB)\b|[sB]\b))|(?:\$([A-Za-z_]\w*+)\s(?:frames|samples|bytes|ms|Hz|kHz|KB|MB|GB)\b)""",
        )
        private val measurementWord = Regex(
            """(?i)^(?:ms|millis|bytes|size|elapsed|pid|uid|version|length|duration|delay|timeout|count|frames|samples|total|done|attempts?|level|seconds|secs|sec|kib|kb|len|streak|left|remaining|age|copied|failures|skipped|stubs|deleted|kept|written|failed|offset|rate|hz|percent|pct|read|sum|max|min|since)$""",
        )
        private val arithmetic = Regex("""\s[-+*/]\s|\.size\b|\.length\b|\.count\(|\.sumOf\b|\.toInt\(|\.toLong\(|\.coerce""")
        private val camel = Regex("""[A-Z]?[a-z0-9]+|[A-Z]+(?![a-z])""")

        fun scan(src: String): List<Hit> {
            val cl = GuardKit.clean(src)
            val fns = GuardKit.functions(cl)
            val hits = mutableListOf<Hit>()
            for (m in sink.findAll(cl.masked)) {
                val open = m.range.last
                val close = GuardKit.matching(cl.masked, open)
                if (close < 0) continue
                for ((at, text) in templates(cl, fns, open, close)) {
                    for (r in listOf(afterKey, beforeUnit)) for (v in r.findAll(text)) {
                        if (!isMeasurement(v.groupValues[1].ifEmpty { v.groupValues[2] })) hits += cl.hit(at + v.range.first)
                    }
                }
            }
            return hits.distinctBy { it.line to it.text }
        }

        /** A word of the expression, split at camelCase humps, names a measurement; or the expression is arithmetic. */
        private fun isMeasurement(expr: String): Boolean =
            arithmetic.containsMatchIn(expr) || className.containsMatchIn(expr.trim()) || expr.contains("failureClass(") ||
                Regex("""[A-Za-z_]\w*""").findAll(expr).any { w -> camel.findAll(w.value).any { measurementWord.matches(it.value) } }
    }

    /**
     * The always-on allowlist, ratcheted PER SITE (round 3, review S R2-L1): each unproven argument is fingerprinted by
     * its file and its normalised expression in guard-sites/AlwaysOnLogAllowlist.tsv. A new or changed expression fails;
     * a fixed one must leave the file (stale); the total never grows past [ALLOWLIST_CEILING]. BabApps #484 (G12-B2)
     * sweeps it to 0 before 2.5.2; the sites left are printed by package so the sweep can be split.
     */
    @Test
    fun noNewRiskyValueInAnAlwaysOnLine() {
        val found = GuardKit.mainSources().flatMap { (p, s) -> Scanner.sites(s).map { "$p\t${it.expr}" to "$p:${it.line}: ${it.text}" } }
        val file = java.io.File(GuardKit.moduleDir, "src/test/resources/guard-sites/AlwaysOnLogAllowlist.tsv")
        if (System.getProperty("guards.mode") == "seed" && !file.exists()) {
            file.parentFile.mkdirs()
            file.writeText(
                "# G12-B r3: always-on sink arguments the allowlist cannot prove hold no person, one per site (file TAB expression).\n" +
                    "# Ratchet: a fixed site leaves this file; nothing is ever added. BabApps #484 sweeps it to 0.\n" +
                    found.map { it.first }.sorted().joinToString("\n") + "\n",
            )
            return
        }
        val listed = file.readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue("the allowlist ratchet holds ${listed.size} sites (ceiling $ALLOWLIST_CEILING)", listed.size <= ALLOWLIST_CEILING)
        val left = listed.groupingBy { it }.eachCount().toMutableMap()
        val fresh = mutableListOf<String>()
        for ((key, where) in found) {
            val n = left[key] ?: 0
            if (n > 0) left[key] = n - 1 else fresh += where
        }
        assertEquals(
            "G12-B: an always-on line carries a value the allowlist cannot prove holds no person. Log safeName(x), failureClass(e), " +
                "describe(e), the enum or the count it stands for, or add a SAFE_LOG_VALUES entry with its reason.",
            emptyList<String>(), fresh,
        )
        val stale = left.filterValues { it > 0 }.keys.sorted()
        assertEquals("stale sites in guard-sites/AlwaysOnLogAllowlist.tsv (fixed: remove them)", emptyList<String>(), stale)
        val byPackage = listed.groupingBy { it.substringBefore('\t').substringBeforeLast('/', "(root)") }.eachCount().toSortedMap()
        println("AlwaysOnLogAllowlist: ${listed.size} sites left (BabApps #484)")
        byPackage.forEach { (pkg, n) -> println("  $pkg: $n") }
    }

    @Test
    fun noNetworkOrDeviceIdentifierInAnyLogLine() = GuardKit.ratchet(
        "AlwaysOnLogIdentifiers",
        "G12-B L9: a log line (AppLogger or an always-on sink) interpolates an SSID, BSSID, MAC, device, host or Bluetooth name, or an alias.",
        GuardKit.mainSources().associate { (p, s) -> p to IdentifierScanner.scan(s) },
        "Fix: log what happened to the network or device (approved, connected, a count), never its name or address.",
    )

    @Test
    fun noNonMeasurementAfterAMeasurementKey() = GuardKit.ratchet(
        "AlwaysOnLogMeasurements",
        "G12-B L7: an always-on line puts a value that is not a measurement right after a measurement key or before a unit, where the redactor keeps digits.",
        GuardKit.mainSources().associate { (p, s) -> p to MeasurementScanner.scan(s) },
        "Fix: put only a size, count or duration there; log anything else under a key the redactor does not exempt.",
    )

    @Test
    fun flagsRiskyValuesAndAcceptsWrappedOnes() {
        assertEquals(1, Scanner.scan("""CallEndLog.record(ctx, "failed: ${'$'}{it.message}")""").size)
        assertEquals(1, Scanner.scan("""UsbDebuggingEvents.record(ctx, "from ${'$'}contactName")""").size)
        assertEquals(0, Scanner.scan("""CallEndLog.record(ctx, "failed: ${'$'}{CallEndLog.describe(e)}")""").size)
        assertEquals(0, Scanner.scan("""CallEndLog.record(ctx, "saved ${'$'}{CallEndLog.safeName(fileName)}")""").size)
        assertEquals(0, Scanner.scan("enum class Mode { A }\nfun f(mode: Mode) { CallEndLog.record(ctx, \"mode ${'$'}mode\") }").size)
        assertEquals(1, Scanner.scan("""CallEndLog.record(ctx, "mode ${'$'}mode")""").size)
        assertEquals(0, Scanner.scan("""AppLogger.i(TAG, "x ${'$'}{it.message}")""").size)
    }

    /** The G14 carry: the Drive journal and its local wrappers are always-on sinks; a class name passes, a name does not. */
    @Test
    fun theDriveJournalAndItsWrappersAreSinks() {
        assertEquals(1, Scanner.scan("""DriveCopyJournal.record(ctx, "tapped Join for ${'$'}{first.take(NAME_CHARS)}")""").size)
        assertEquals(1, Scanner.scan("""journal(context, "set aside '${'$'}{name.take(NAME_LOG_CHARS)}'")""").size)
        assertEquals(1, Scanner.scan("""journal(context, "the offer could not be posted: ${'$'}{it.message}")""").size)
        assertEquals(1, Scanner.scan("""journal("re-linked '${'$'}shownFrom' from '${'$'}displayName'")""").size)
        assertEquals(0, Scanner.scan("""journal(context, "the offer could not be posted: ${'$'}{it.javaClass.simpleName}")""").size)
        assertEquals(0, Scanner.scan("""journal(context, "failed again: ${'$'}{renamed.exceptionOrNull()?.javaClass?.simpleName}")""").size)
        assertEquals(1, Scanner.scan("""journal(context, "failed again: ${'$'}{renamed.exceptionOrNull()?.message}")""").size)
        assertEquals(0, Scanner.scan("""DriveCopyJournal.record(ctx, "join ${'$'}{CallEndLog.safeName(first)} + ${'$'}{CallEndLog.safeName(then)}")""").size)
        assertEquals(0, Scanner.scan("""private fun journal(context: Context, line: String) { DriveCopyJournal.record(context, "x: ${'$'}line") }""").size)
        assertEquals(1, Scanner.scan("""obj.journal(ctx, "x ${'$'}name")""").size)
        assertEquals(1, Scanner.scan("""timeline(context, "recorder bring-up for ${'$'}contactName")""").size)
        assertEquals(0, Scanner.scan("""journal("listed ${'$'}{listing.names.size} entries, set=${'$'}{driveFolderUri != null}")""").size)
        assertEquals(1, Scanner.scan("""journal("listed ${'$'}{listing.names.first()}")""").size)
        assertEquals(1, Scanner.scan("""journal(context, "nothing re-linked: '${'$'}shownFrom'")""").size)
    }

    /** Round 2 (review S-M3): every leak form the blacklist missed trips the allowlist (the mutation samples). */
    @Test
    fun everyUnprovenFormTrips() {
        val leaks = listOf(
            """CallEndLog.record(ctx, "failed: ${'$'}e")""",
            """CallEndLog.record(ctx, "failed: ${'$'}it")""",
            """DriveCopyJournal.record(ctx, "copy ${'$'}file")""",
            """journal("row ${'$'}rec")""",
            """journal("state ${'$'}{state.toString()}")""",
            """CallEndLog.record(ctx, "from " + contactName)""",
            """CallEndLog.record(ctx, String.format("from %s", contactName))""",
            """UsbDebuggingEvents.record(ctx, "from %s".format(contactName))""",
            """this.journal(ctx, "x ${'$'}title")""",
            """timeline(context, "label ${'$'}label")""",
            // Round 3 (S R2-M1, G R2-M3): a safe token inside an expression no longer whitelists the whole of it.
            """journal("copy ${'$'}{name + ".opus"}")""",
            """journal("copy ${'$'}{if (n != null) n else displayName}")""",
            """journal("copy ${'$'}{name.substring(0, name.length)}")""",
            """CallEndLog.record(ctx, listOf(CallEndLog.safeName(a), b).joinToString())""",
            "fun f(ctx: Context, contactName: String) {\n    val line = \"from \" + contactName\n    CallEndLog.record(ctx, line)\n}",
            """journal("first ${'$'}{if (list.isNotEmpty()) list.first().displayName else "none"}")""",
            """journal("x ${'$'}{displayName.ifEmpty { CallEndLog.safeName(x) }}")""",
            "fun f(ctx: Context) {\n    var line = \"start\"\n    line = contactName\n    CallEndLog.record(ctx, line)\n}",
        )
        leaks.forEach { assertEquals(it, 1, Scanner.scan(it).size) }
        val safe = listOf(
            """CallEndLog.record(ctx, "literal only")""",
            """CallEndLog.record(ctx, "saved ${'$'}{CallEndLog.safeName(n)} in ${'$'}{SystemClock.elapsedRealtime() - t0}ms")""",
            """CallEndLog.record(ctx, "threw ${'$'}{e.javaClass.simpleName}" + " and " + CallEndLog.failureClass(e))""",
            "fun f(n: Int, ok: Boolean) { journal(\"count ${'$'}n ok=${'$'}ok\") }",
            """journal("state ${'$'}{if (on) "on" else "off"}")""",
        )
        safe.forEach { assertEquals(it, 0, Scanner.scan(it).size) }
    }

    @Test
    fun followsALocalValPassedToTheSink() {
        val bad = "fun f(ctx: Context, contactName: String) {\n    val line = \"from ${'$'}contactName\"\n    CallEndLog.record(ctx, line)\n}"
        val good = "fun f(ctx: Context, contactName: String) {\n    val line = \"from ${'$'}{CallEndLog.safeName(contactName)}\"\n    CallEndLog.record(ctx, line)\n}"
        assertEquals(listOf(3), Scanner.scan(bad).map { it.line }) // the site, where the local reaches the sink
        assertEquals(0, Scanner.scan(good).size)
    }

    /** Design §9 SsidNeverLoggedTest's scan sample: an SSID in a recorder AppLogger line trips the scan. */
    @Test
    fun identifierScanTripsOnAnSsidInAnyLogCall() {
        assertEquals(1, IdentifierScanner.scan("""AppLogger.i(TAG, "x ${'$'}{identity.ssid}")""").size)
        assertEquals(1, IdentifierScanner.scan("""AppLogger.d(TAG, "bt ${'$'}btName")""").size)
        assertEquals(1, IdentifierScanner.scan("""TransportTimeline.event(ctx, "host ${'$'}{info.hostName}")""").size)
        assertEquals(1, IdentifierScanner.scan("""journal("ap ${'$'}{wifi.bssid}")""").size)
        assertEquals(0, IdentifierScanner.scan("""AppLogger.i(TAG, "approved (alwaysAllow=${'$'}alwaysAllow)")""").size)
        assertEquals(0, IdentifierScanner.scan("""AppLogger.i(TAG, "key ${'$'}{SaltedKey.render(bssid, salt)}")""").size)
    }

    @Test
    fun measurementScanTripsOnANameAfterAMeasurementKey() {
        assertEquals(1, MeasurementScanner.scan("""CallEndLog.record(ctx, "size=${'$'}contact")""").size)
        assertEquals(1, MeasurementScanner.scan("""DriveCopyJournal.record(ctx, "took ${'$'}{peer.number}ms")""").size)
        assertEquals(1, MeasurementScanner.scan("""journal("elapsedMs=${'$'}{entry.label}")""").size)
        assertEquals(0, MeasurementScanner.scan("""CallEndLog.record(ctx, "size=${'$'}sizeBytes elapsed=${'$'}{elapsedMs}ms")""").size)
        assertEquals(0, MeasurementScanner.scan("""journal("after ${'$'}{SystemClock.elapsedRealtime() - started}ms")""").size)
        assertEquals(0, MeasurementScanner.scan("""journal("copy ${'$'}{sourceSize}B count=${'$'}{names.size}")""").size)
        assertEquals(0, MeasurementScanner.scan("""AppLogger.i(TAG, "size=${'$'}contact")""").size)
        assertEquals(0, MeasurementScanner.scan("""CallEndLog.record(ctx, "note write failed (${'$'}failureClass)")""").size)
    }
}
