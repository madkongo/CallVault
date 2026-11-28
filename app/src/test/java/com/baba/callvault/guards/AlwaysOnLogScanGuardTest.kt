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
        /** The per-site ratchet after round 4 derived the forwarders and scanned their callers (714 sites; 718 after the G10-F and G17-B merges); BabApps #484 brings it to 0. */
        const val ALLOWLIST_CEILING = 539

        /**
         * The always-on sinks. `journal(` and `timeline(` are local wrappers (every one in the app forwards to
         * DriveCopyJournal, TransportTimeline or UsbDebuggingEvents); a declaration (`fun journal(`) carries no template.
         */
        const val ALWAYS_ON_SINKS =
            """CallEndLog\.(?:record|decision)|CallDecisionJournal\.record|alwaysOnFile\.record|TransportTimeline\.\w+|UsbDebuggingEvents\.record|SetupJournal\.record|DriveCopyJournal\.record|(?<![.\w])(?:journal|timeline)"""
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
        private val sink = Regex("""(?<!fun )(?:\b(?:CallEndLog\.(?:record|decision)|CallDecisionJournal\.record|alwaysOnFile\.record|TransportTimeline\.\w+|UsbDebuggingEvents\.record|SetupJournal\.record|DriveCopyJournal\.record)|(?<![\w])(?:\w+\.)?(?:journal|timeline))\s*\(""")
        private val contextArg = Regex("""^(?:context|ctx|app|appContext|applicationContext|this|it\.context|requireContext\(\)|context\.applicationContext|this@\w+)$""")
        private val namedArg = Regex("""^[A-Za-z_]\w*\s*=(?!=)""")
        private val badName = Regex("""^(?:e|it|t|file|rec|entry|error|ex|throwable)$""")
        private val badAnywhere = Regex("""\.toString\(\)|\.message\b|\.localizedMessage\b|\.stackTraceToString\(""")
        private val numberLiteral = Regex("""^-?\d+(?:\.\d+)?[LuUfF]?$|^0x[0-9a-fA-F]+L?$""")
        private val identifier = Regex("""^[A-Za-z_]\w*$""")
        private val safeWholeCall = Regex(
            """^(?:(?:com\.baba\.callvault\.system\.diagnostics\.)?CallEndLog\.)?(?:safeName|failureClass)\(|^(?:com\.baba\.callvault\.system\.diagnostics\.)?CallEndLog\.describe\(|^SaltedKey\.render\(|^SafeLine\.of\(|^DriveDiagnostics\.(?:uriTag|permission|memory|network|copierExits)\(""",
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

        /**
         * Round 4 (review R3-M2): the always-on FORWARDERS, derived mechanically and transitively. A function (a local or
         * private `log`, an interface `record` override, an object's `trace`) whose `String` parameter flows into a sink
         * call is itself a sink, by name: unqualified calls in its file, `Owner.name(` anywhere, and `x.name(` in a file
         * that declares the abstract interface method it overrides. A lambda passed as `name = { … sink(…, it) }` makes
         * `name(` a sink in the files that declare a `name: (String) -> Unit` parameter. Inside a forwarder its own
         * parameters are safe: every call to it is scanned.
         */
        class Sinks(
            val local: Map<String, Set<String>>,
            val qualified: Set<String>,
            val anyReceiver: Map<String, Set<String>>,
            val lambdaNames: Set<String> = emptySet(),
            /** For a derived forwarder name: the positions and names of the String parameters it forwards. */
            val forwarded: Map<String, Pair<Set<Int>, Set<String>>> = emptyMap(),
        ) {
            fun regexFor(path: String?, extraLocal: Set<String>): Regex {
                val names = (path?.let { local[it] }.orEmpty() + extraLocal)
                val parts = mutableListOf(BASE_SINKS)
                if (names.isNotEmpty()) parts += """(?<![\w.])(?:${names.joinToString("|") { Regex.escape(it) }})"""
                if (qualified.isNotEmpty()) parts += """\b(?:${qualified.joinToString("|") { Regex.escape(it) }})"""
                path?.let { anyReceiver[it] }?.takeIf { it.isNotEmpty() }?.let { parts += """\b\w+\.(?:${it.joinToString("|") { n -> Regex.escape(n) }})""" }
                return Regex("""(?<!fun )(?:${parts.joinToString("|")})\s*\(""")
            }
        }

        private const val BASE_SINKS =
            """\b(?:CallEndLog\.(?:record|decision)|CallDecisionJournal\.record|alwaysOnFile\.record|TransportTimeline\.\w+|UsbDebuggingEvents\.record|SetupJournal\.record|DriveCopyJournal\.record)|(?<![\w])(?:\w+\.)?(?:journal|timeline)"""

        val derived: Sinks by lazy { derive(GuardKit.mainSources()) }

        /** The forwarders of [sources] (path to text), to a fixed point. */
        fun derive(sources: List<Pair<String, String>>): Sinks {
            val cleaned = sources.map { (p, s) -> Triple(p, GuardKit.clean(s), s) }
            val fnsOf = cleaned.associate { (p, cl, _) -> p to GuardKit.functions(cl) }
            val local = HashMap<String, MutableSet<String>>()
            val qualified = HashSet<String>()
            val overrides = HashSet<String>()
            val lambdaNames = HashSet<String>()
            val forwarded = HashMap<String, Pair<MutableSet<Int>, MutableSet<String>>>()
            var changed = true
            var rounds = 0
            while (changed && rounds < MAX_ROUNDS) {
                changed = false
                rounds++
                val sinks = Sinks(local, qualified, anyReceiverFor(cleaned, overrides))
                for ((path, cl, _) in cleaned) {
                    // AppLogger is the debug log; its feed into SetupJournal keeps only SetupJournalPolicy's tags. Deriving
                    // through it would make every AppLogger call a sink: a known scope limit (review R3-L3), not followed.
                    if (path == APP_LOGGER) continue
                    val re = sinks.regexFor(path, emptySet())
                    for (fn in fnsOf.getValue(path)) {
                        val params = paramsOf(cl.code, fn).keys.toList()
                        val strings = paramsOf(cl.code, fn).filterValues { it == "String" }.keys
                        if (strings.isEmpty()) continue
                        val body = cl.code.substring(fn.bodyStart, minOf(cl.code.length, fn.bodyEnd + 1))
                        val masked = cl.masked.substring(fn.bodyStart, minOf(cl.masked.length, fn.bodyEnd + 1))
                        val flowing = strings.filter { p ->
                            re.findAll(masked).any { m ->
                                val close = GuardKit.matching(masked, m.range.last)
                                close > 0 && Regex("""(?<![\w.])${Regex.escape(p)}(?!\w)""").containsMatchIn(body.substring(m.range.last, close))
                            }
                        }
                        if (flowing.isEmpty()) continue
                        if (local.getOrPut(path) { HashSet() }.add(fn.name)) changed = true
                        // G12-A1 round 2 (L4): a fixed sink that also forwards (CallEndLog.decision, CallDecisionJournal.record) is
                        // not derived again by its bare name: every argument of its calls is read already, and its positions keyed
                        // by name alone would land on another owner's function of the same name (AdbShell.decision).
                        val owner = ownerOf(cl, fn.bodyStart)
                        if (owner != null && BASE_NAME.containsMatchIn("$owner.${fn.name}(")) continue
                        val entry = forwarded.getOrPut(fn.name) { HashSet<Int>() to HashSet() }
                        flowing.forEach { p -> entry.first.add(params.indexOf(p)); entry.second.add(p) }
                        owner?.let { if (qualified.add("$it.${fn.name}")) changed = true }
                        if (fn.modifiers.contains("override") && overrides.add(fn.name)) changed = true
                    }
                    // `name = { … sink(…, it|line) }`: a log lambda handed to a parameter named `name`.
                    for (lm in Regex("""\b(\w+)\s*=\s*\{""").findAll(cl.masked)) {
                        val open = lm.range.last
                        val close = GuardKit.matching(cl.masked, open)
                        if (close < 0) continue
                        val inner = cl.masked.substring(open, close)
                        if (re.containsMatchIn(inner) && lambdaNames.add(lm.groupValues[1])) changed = true
                    }
                    for (n in lambdaNames) {
                        if (Regex("""\b${Regex.escape(n)}\s*:\s*(?:suspend\s*)?\(String\)\s*->\s*Unit""").containsMatchIn(cl.code) &&
                            local.getOrPut(path) { HashSet() }.add(n)
                        ) changed = true
                    }
                }
            }
            return Sinks(local, qualified, anyReceiverFor(cleaned, overrides), lambdaNames, forwarded)
        }

        /** For each file declaring an abstract `fun name(…: String)` that a forwarding override implements: those names. */
        private fun anyReceiverFor(cleaned: List<Triple<String, Cleaned, String>>, overrides: Set<String>): Map<String, Set<String>> =
            cleaned.associate { (p, cl, _) ->
                p to overrides.filter { n -> Regex("""(?<!override )\bfun\s+${Regex.escape(n)}\s*\([^)]*:\s*String\)\s*(?:\n|$|;)""", RegexOption.MULTILINE).containsMatchIn(cl.masked) }.toSet()
            }.filterValues { it.isNotEmpty() }

        /** The object or class a declaration at [at] belongs to (the nearest one opened before it and still open). */
        private fun ownerOf(cl: Cleaned, at: Int): String? {
            return Regex("""\b(?:object|class)\s+(\w+)[^{]*\{""").findAll(cl.masked.substring(0, at)).lastOrNull { m ->
                val open = cl.masked.indexOf('{', m.range.first)
                open >= 0 && GuardKit.matching(cl.masked, open).let { it < 0 || it > at }
            }?.groupValues?.get(1)
        }

        private const val MAX_ROUNDS = 6
        private const val APP_LOGGER = "utils/AppLogger.kt"

        fun sites(src: String, path: String? = null): List<Site> {
            val cl = GuardKit.clean(src)
            val fns = GuardKit.functions(cl)
            val known = enums + Regex("""\benum class (\w+)""").findAll(src).map { it.groupValues[1] }
            // A sample with no path derives its own forwarders; a main source uses the derivation over all sources.
            val sinks = if (path == null) derive(listOf("sample.kt" to src)) else derived
            val re = sinks.regexFor(path ?: "sample.kt", emptySet())
            val forwarders = sinks.local[path ?: "sample.kt"].orEmpty()
            val out = mutableListOf<Site>()
            for (m in re.findAll(cl.masked)) {
                val open = m.range.last
                val close = GuardKit.matching(cl.masked, open)
                if (close < 0) continue
                val fn = fns.filter { open in it.bodyStart..it.bodyEnd }.minByOrNull { it.bodyEnd - it.bodyStart }
                val ctx = Ctx(cl.code, fn, known, wrapperParams(cl, fn, forwarders) + lambdaParams(cl, open, sinks.lambdaNames))
                val args = splitTop(cl.masked.substring(open + 1, close), ",")
                // A derived forwarder: only the arguments in the positions (or names) of the parameters it forwards.
                val callee = Regex("""(\w+)\s*\($""").find(m.value)?.groupValues?.get(1)
                val only = callee?.let { c -> sinks.forwarded[c].takeIf { !BASE_NAME.matches(m.value) } }
                for ((k, r) in args.withIndex()) {
                    val start = open + 1 + r.first
                    var expr = cl.code.substring(start, open + 1 + r.last + 1).trim()
                    if (only != null) {
                        val named = namedArg.find(expr)?.let { expr.substringBefore('=').trim() }
                        if (named != null) { if (named !in only.second) continue else { expr = expr.substringAfter('=').trim(); if (!safe(expr, ctx, 0)) { val hit = cl.hit(start); out += Site(hit.line, hit.text, expr.replace(Regex("""\s+"""), " ")) }; continue } }
                        else if (k !in only.first) continue
                    }
                    if (k == 0 && args.size > 1 && contextArg.matches(expr)) continue
                    // A named argument: only a text-like one carries a line (`always = true`, `gate = g` do not).
                    // A named argument's VALUE is scanned whatever its name (round 5, R4-M2: fail closed); only a provably
                    // safe value (`always = true`) passes.
                    namedArg.find(expr)?.let { na -> expr = expr.substring(na.range.last + 1).trim() }
                    if (!safe(expr, ctx, 0)) {
                        val at = start + (cl.code.substring(start).length - cl.code.substring(start).trimStart().length)
                        val hit = cl.hit(at)
                        out += Site(hit.line, hit.text, expr.replace(Regex("""\s+"""), " "))
                    }
                }
            }
            return out
        }

        /**
         * Inside a log lambda handed to a forwarding parameter (`log = { CallEndLog.record(ctx, it) }`), the lambda's own
         * parameter: every call of `log(` is scanned where the parameter is declared.
         */
        private fun lambdaParams(cl: Cleaned, at: Int, names: Set<String>): Set<String> {
            val out = HashSet<String>()
            for (lm in Regex("""\b(\w+)\s*=\s*\{""").findAll(cl.masked)) {
                if (lm.groupValues[1] !in names || lm.range.first > at) continue
                val open = lm.range.last
                val close = GuardKit.matching(cl.masked, open)
                if (close < at) continue
                out += Regex("""^\{\s*(\w+)\s*->""").find(cl.code.substring(open))?.groupValues?.get(1) ?: "it"
            }
            return out
        }

        /** A call of one of the fixed sinks (all its arguments are scanned). */
        private val BASE_NAME = Regex("""(?:CallEndLog\.(?:record|decision)|CallDecisionJournal\.record|alwaysOnFile\.record|TransportTimeline\.\w+|UsbDebuggingEvents\.record|SetupJournal\.record|DriveCopyJournal\.record|(?<![\w])(?:\w+\.)?(?:journal|timeline))\s*\($""")


        /** Inside a forwarder (`journal`, `timeline`, or a derived one), its own parameters: every call to it is scanned. */
        private fun wrapperParams(cl: Cleaned, fn: Fn?, forwarders: Set<String>): Set<String> {
            if (fn == null || (fn.name != "journal" && fn.name != "timeline" && fn.name !in forwarders)) return emptySet()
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
            if (e in ctx.wrapperParams) return true
            if (badName.matches(e) || badAnywhere.containsMatchIn(e)) return false
            if (numberLiteral.matches(e) || e == "true" || e == "false" || e == "null") return true
            // An enum constant: `Reason.TOO_SHORT`, `VoipOutcome.Reason.NO_AUDIO` (a segment is one of the app's enums).
            Regex("""^(?:[A-Za-z_]\w*\.)+([A-Z][A-Z0-9_]*)$""").matchEntire(e)?.let { mm ->
                if (e.split('.').dropLast(1).any { it in ctx.enums }) return true
            }
            val m = GuardKit.clean(e).masked
            splitTopOp(e, m, " ?: ")?.let { parts -> return parts.all { safe(it, ctx, depth + 1) } }
            ifElse(e, m)?.let { (a, b) -> return safe(a, ctx, depth + 1) && safe(b, ctx, depth + 1) }
            if (e.startsWith("when") || e.startsWith("try") || m.contains("->") || m.contains("{")) return false
            if (booleanOps.any { topLevelIndex(m, it) >= 0 } || (e.startsWith("!") && !e.startsWith("!!"))) return true
            splitTopOp(e, m, " + ")?.let { parts -> return parts.all { safe(it, ctx, depth + 1) } }
            // Round 4 (R3-M1): `-`, `*`, `/`, `%` are a number only when every operand is one (`Set - Set`, `Path / name` are not).
            for (op in numberOps) splitTopOp(e, m, op)?.let { parts -> return parts.all { numeric(it, ctx, depth + 1) } }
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
                if (identifier.matches(selector) && identifier.matches(receiver)) return receiverPropertySafe(receiver, selector, ctx)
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
                val body = ctx.code.substring(fn.bodyStart, minOf(ctx.code.length, fn.bodyEnd + 1))
                // Round 4 (R3-M1): a lambda parameter of this name shadows the function's own: not proven.
                if (Regex("""\{\s*\(?(?:[\w\s:,]*,\s*)?${Regex.escape(name)}\s*(?::\s*[\w.?]+\s*)?(?:,[\w\s:,]*)?\)?\s*->""").containsMatchIn(body)) return false
                paramsOf(ctx.code, fn)[name]?.let { return isSafeType(it, ctx.enums) }
                val decl = Regex("""\b(?:val|var)\s+${Regex.escape(name)}\b\s*(?::\s*([\w.]+)\??)?\s*(=\s*)?""").find(body)
                if (decl != null) {
                    decl.groupValues[1].takeIf { it.isNotEmpty() }?.let { if (isSafeType(it, ctx.enums)) return true }
                    val values = mutableListOf<String>()
                    if (decl.groups[2] != null) values += statementAt(body, decl.range.last + 1)
                    // Every later assignment, `+=` and `-=` included, to the end of its STATEMENT (continuation lines too).
                    for (asg in Regex("""(?<![\w.])${Regex.escape(name)}\s*([+-]?)=(?!=)\s*""").findAll(body)) {
                        if (asg.range.first in decl.range) continue
                        values += statementAt(body, asg.range.last + 1)
                    }
                    if (values.isEmpty()) return false
                    return values.all { v -> balanced(v) && safe(v.trim().removeSuffix(";"), ctx, depth + 1) }
                }
            }
            return typedSafe(name, ctx)
        }

        /**
         * The text of the statement starting at [from]: to the end of its line with brackets balanced, plus the next lines
         * while they continue it (`?:`, `.`, `?.`, `+`, `-`, `&&`, `||`), so a next-line `?: name` or `.plus(name)` is read.
         */
        private fun statementAt(body: String, from: Int): String {
            var end = from
            var depth = 0
            val masked = GuardKit.clean(body).masked
            while (end < masked.length) {
                val c = masked[end]
                when (c) {
                    '(', '[', '{' -> depth++
                    ')', ']', '}' -> { if (depth == 0) break; depth-- }
                    '\n' -> if (depth == 0) {
                        val next = masked.substring(end + 1).trimStart(' ', '\t')
                        if (CONTINUATION.none { next.startsWith(it) }) break
                    }
                }
                end++
            }
            return body.substring(from, end).replace(Regex("""\s*\n\s*"""), " ")
        }

        private val CONTINUATION = listOf("?:", "?.", ".", "+", "-", "&&", "||")

        /** A property or constant of the file: EVERY declaration of [name] in it has a safe type, or it is a literal constant. */
        private fun typedSafe(name: String, ctx: Ctx): Boolean {
            val typed = Regex("""\b(?:val|var)\s+${Regex.escape(name)}\s*:\s*([\w.]+)\??""").findAll(ctx.code).map { it.groupValues[1] }.toList()
            val untyped = Regex("""\b(?:val|var)\s+${Regex.escape(name)}\s*=""").containsMatchIn(ctx.code.replace(Regex("""\bconst\s+val"""), "const"))
            if (typed.isNotEmpty()) return !untyped && typed.all { isSafeType(it, ctx.enums) }
            val const = Regex("""\bconst\s+val\s+${Regex.escape(name)}\s*=\s*(.+)""").find(ctx.code)?.groupValues?.get(1)?.trim()
            if (const != null) return numberLiteral.matches(const) || Regex(""""[^"$]*"""").matches(const)
            return false
        }

        /**
         * `x.prop` by the RECEIVER's type (round 4, R3-M1 / S-L2): `x` declared (a parameter or local) as a class of this
         * file whose own `val prop:` is a safe type. Anything else is not proven.
         */
        private fun receiverPropertySafe(receiver: String, prop: String, ctx: Ctx): Boolean {
            val type = typeOf(receiver, ctx) ?: return false
            val cl = GuardKit.clean(ctx.code)
            val cls = Regex("""\b(?:data\s+)?class\s+${Regex.escape(type)}\b""").find(cl.masked) ?: return false
            val open = cl.masked.indexOf('{', cls.range.last).takeIf { it >= 0 }
            val headerEnd = open ?: ctx.code.length
            val close = open?.let { GuardKit.matching(cl.masked, it) }?.takeIf { it > 0 } ?: headerEnd
            val text = ctx.code.substring(cls.range.first, close)
            val decl = Regex("""\b(?:val|var)\s+${Regex.escape(prop)}\s*:\s*([\w.]+)""").findAll(text).map { it.groupValues[1] }.toList()
            return decl.isNotEmpty() && decl.all { isSafeType(it, ctx.enums) }
        }

        private fun typeOf(name: String, ctx: Ctx): String? {
            ctx.fn?.let { fn ->
                paramsOf(ctx.code, fn)[name]?.let { return it.substringAfterLast('.') }
                val body = ctx.code.substring(fn.bodyStart, minOf(ctx.code.length, fn.bodyEnd + 1))
                Regex("""\b(?:val|var)\s+${Regex.escape(name)}\s*:\s*([\w.]+)""").find(body)?.let { return it.groupValues[1].substringAfterLast('.') }
            }
            return Regex("""\b(?:val|var)\s+${Regex.escape(name)}\s*:\s*([\w.]+)""").find(ctx.code)?.groupValues?.get(1)?.substringAfterLast('.')
        }

        /** Whether [raw] is provably a number: a literal, a clock or pid read, a count, a numeric name, or arithmetic of those. */
        private fun numeric(raw: String, ctx: Ctx, depth: Int): Boolean {
            if (depth > MAX_DEPTH) return false
            val e = stripParens(raw.trim())
            if (numberLiteral.matches(e) || e in safeExact || e == "runAttemptCount") return true
            val m = GuardKit.clean(e).masked
            for (op in numberOps + " + ") splitTopOp(e, m, op)?.let { parts -> return parts.all { numeric(it, ctx, depth + 1) } }
            lastSelector(e, m)?.let { (_, sel) -> return sel in setOf("size", "length", "ordinal", "count()", "toInt()", "toLong()", "inWholeMilliseconds", "inWholeSeconds") }
            if (identifier.matches(e)) {
                typeOf(e, ctx)?.let { return it in NUMBERS }
                // An untyped local or property: its initializer (and every assignment) must be a number.
                val scope = ctx.fn?.let { ctx.code.substring(it.bodyStart, minOf(ctx.code.length, it.bodyEnd + 1)) }
                for (text in listOfNotNull(scope, ctx.code)) {
                    val decls = Regex("""\b(?:val|var)\s+${Regex.escape(e)}\s*=\s*""").findAll(text).toList()
                    if (decls.isNotEmpty()) return decls.all { numeric(statementAt(text, it.range.last + 1), ctx, depth + 1) }
                }
            }
            return false
        }

        private val NUMBERS = setOf("Int", "Long", "Double", "Float", "Short", "Byte", "UInt", "ULong")

        private fun isSafeType(type: String, enums: Set<String>) = type.substringAfterLast('.').let { it in numberTypes || it in enums || it == "SafeLine" }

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
            // G12-A1 (BabApps #442). Typed builders whose every rendered value is an enum, a number, a Boolean or a literal.
            "CarrierDecision.line(code, direction, callAt, settings, rule)" to
                "CarrierDecision.line: Code (enum: word, key, why literals), RecordingDirection (enum -> in/out/?), callAt (Long), " +
                "Settings (a data class of Boolean?, Int? and IgnoreContactsMode? fields only, rendered as on/off/?, numbers, enum " +
                "names and list COUNTS), Rule (enum: the AutoRecord.RULE_* literals or 'another rule'); no String input at all",
            "VoipOutcome.line(VoipOutcome.Reason.MASTER_SWITCH_OFF, null, null)" to
                "VoipOutcome.line with an enum reason outside NAMES_APP and null sizes: the kind word, the reason name and its why " +
                "literal, and '?' twice; no app, no number",
            "VoipOutcome.line(VoipOutcome.Reason.VOIP_SWITCHED_OFF, null, null)" to
                "VoipOutcome.line with an enum reason outside NAMES_APP and null sizes: the kind word, the reason name and its why " +
                "literal, and '?' twice; no app, no number",
            "capturePathName()" to
                "AudioRecordingEngine.capturePathName -> CallEndLog.capturePathName: one of five string literals chosen by Booleans",
            "RouteRead.of(diagnostics)" to
                "RouteRead.of (the app call's end): the same builder as RouteRead.of(lastDiagnostics) below",
            "RouteRead.of(lastDiagnostics)" to
                "RouteRead.of: one of fixed literals, or 'scrcpy (direct failed: <Class>)' where <Class> must match a plain " +
                "identifier (letters, digits, _ and dollar, at most 64) (an exception class name, code), plus '(+n more)' with a count; the " +
                "recorder's message is never printed",
            "ConnectPortFinder.lastOutcome" to "built in ConnectPortFinder from fixed text, port numbers, counts, an enum and the raw init.svc.mdnsd system property (a service state such as running/stopped): no person (round 4, S-L8)",
        )
    }

    /** Security L9: any log call, AppLogger (the debug log, the recorder's ring) included. */
    object IdentifierScanner {
        private val sink = Regex("""\b(?:AppLogger\.[vdiwe]|$ALWAYS_ON_SINKS)\s*\(""")
        // Round 4 (S-L3): host, ip, serial, mac and email too.
        private val identifier = Regex("""(?i)ssid|bssid|\.mac\b|\bmac\b|macaddr|devicename|hostname|\bhost\b|\bip\b|ipaddress|\bserial\b|email|btname|alias""")

        fun scan(src: String): List<Hit> {
            val (cl, found) = interpolations(src, sink)
            // A host through TraceText.scrubHosts is its typed form (`<ip:private>`), never the address.
            return found.filter { (_, expr) -> !expr.contains("SaltedKey.render(") && !expr.contains("scrubHosts") && identifier.containsMatchIn(expr) }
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
        val found = GuardKit.mainSources().flatMap { (p, s) -> Scanner.sites(s, p).map { "$p\t${it.expr}" to "$p:${it.line}: ${it.text}" } }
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

    /** G12-A1: the decisions sink and its journal are scanned like record; a moved line keeps its fingerprint (the expression). */
    @Test
    fun theDecisionSinksAreScanned() {
        // CallEndLog.decision is a fixed sink like record (every argument scanned); a sample is also scanned as a main file.
        fun asMain(src: String) = Scanner.sites(src, "services/call/Sample.kt")
        assertEquals(1, asMain("""fun f() { CallEndLog.decision(ctx, "from ${'$'}contactName") }""").size)
        // Round 2 L4: the decisions file's sink and the file writer itself are fixed sinks: every argument of every call is read.
        assertEquals(1, Scanner.scan("""CallDecisionJournal.record(ctx, "failed: ${'$'}{it.message}")""").size)
        assertEquals(1, Scanner.scan("""alwaysOnFile.record(ctx, "from ${'$'}contactName", 1L)""").size)
        assertEquals(0, Scanner.scan("""CallDecisionJournal.record(ctx, "phone call decision: OFFER")""").size)
        // The file writer is built only by the two always-on owners, each under the one name the scan reads.
        val built = GuardKit.mainSources().filter { (_, src) -> Regex("""(?<!class )\bAlwaysOnFile\(""").containsMatchIn(GuardKit.clean(src).masked) }.map { it.first }.sorted()
        assertEquals(listOf("integrations/adb/UsbDebuggingEvents.kt", "system/diagnostics/CallDecisionJournal.kt"), built)
        GuardKit.mainSources().filter { (p, _) -> p in built }.forEach { (p, src) ->
            assertTrue(p, Regex("""private val alwaysOnFile = AlwaysOnFile\(""").containsMatchIn(src))
        }
        assertEquals(1, IdentifierScanner.scan("""CallDecisionJournal.record(ctx, "ap ${'$'}{wifi.ssid}")""").size)
        assertEquals(0, asMain("""fun f() { CallEndLog.decision(ctx, "phone call outcome: DISCARDED ${'$'}{CallEndLog.safeName(name)}") }""").size)
        assertEquals(1, IdentifierScanner.scan("""CallEndLog.decision(ctx, "ap ${'$'}{wifi.ssid}")""").size)
        assertEquals(1, MeasurementScanner.scan("""CallEndLog.decision(ctx, "size=${'$'}contact")""").size)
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

    /**
     * G12-B2 F0b (design §6.4): while the value scanner exists, an argument that is a `SafeLine.of(...)`, or a name typed
     * SafeLine (a parameter, a property, or a local made by `SafeLine.of(...)`), counts as safe: the type is the proof. The
     * String forms are scanned as before, and a String glued to a SafeLine's text is not proven.
     */
    @Test
    fun aSafeLineArgumentIsProvenByItsType() {
        val safe = listOf(
            """CallEndLog.record(ctx, SafeLine.of(CallEndLines.CALL_LINE, Arg.line(other)))""",
            """CallEndLog.decision(ctx, SafeLine.of(DecisionLines.PHONE_NOT_STARTED, Arg.code(reason)))""",
            """UsbDebuggingEvents.record(ctx, SafeLine.of(WriterLines.VOCABULARY_INSTALL_REFUSED), 1L)""",
            """journal(SafeLine.of(DriveLines.X, Arg.recording(name)))""",
            "fun f(ctx: Context, line: SafeLine) {\n    CallEndLog.record(ctx, line)\n}",
            "fun f(ctx: Context) {\n    val line = SafeLine.of(CallEndLines.CALL_LINE)\n    CallEndLog.record(ctx, line)\n}",
            "fun f(ctx: Context) {\n    val line: SafeLine = build()\n    CallEndLog.record(ctx, line)\n}",
            "class A(private val line: SafeLine) { fun f(ctx: Context) { CallEndLog.record(ctx, line) } }",
        )
        safe.forEach { assertEquals(it, 0, Scanner.scan(it).size) }
        val unsafe = listOf(
            """CallEndLog.record(ctx, SafeLine.of(CallEndLines.CALL_LINE).render() + contactName)""",
            """CallEndLog.record(ctx, "from ${'$'}contactName")""",
            // A String-taking forwarder is not safe by itself: its CALLER is scanned, and this one passes a name.
            "fun f(ctx: Context, line: String) {\n    CallEndLog.record(ctx, line)\n}\nfun g(ctx: Context) { f(ctx, \"from ${'$'}contactName\") }",
            "fun f(ctx: Context) {\n    val line = SafeLine.of(CallEndLines.CALL_LINE).render() + contactName\n    CallEndLog.record(ctx, line)\n}",
            "fun f(ctx: Context, line: SafeLine, contactName: String) {\n    CallEndLog.record(ctx, line.render() + contactName)\n}",
        )
        unsafe.forEach { assertEquals(it, 1, Scanner.scan(it).size) }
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
            // Round 5 (R4-M2): a named argument is scanned whatever its name.
            """DriveCopyJournal.record(ctx, rawLine = name)""",
            // Round 4 (R3-M1): the six forms.
            "fun f(ctx: Context) {\n    var line = \"from \"\n    line += contactName\n    CallEndLog.record(ctx, line)\n}",
            "fun f(ctx: Context) {\n    val who = CallEndLog.safeName(a)\n        ?: contactName\n    CallEndLog.record(ctx, who)\n}",
            "fun f(ctx: Context) {\n    val who = \"call \"\n        .plus(contactName)\n    CallEndLog.record(ctx, who)\n}",
            """journal("names ${'$'}{selectedNames - excluded}")""",
            """journal("path ${'$'}{dir / name}")""",
            "class A(val number: Long)\nclass B(val number: String)\nfun f(call: B) { journal(\"x ${'$'}{call.number}\") }",
            "fun f(name: Int, names: List<String>) { names.forEach { name -> journal(\"x ${'$'}name\") } }",
            // Round 4 (R3-M2): callers of a derived forwarder are scanned: a local fun, a lambda param, an interface override.
            "private fun say(line: String) = CallEndLog.record(ctx, line)\nfun g() { say(\"from ${'$'}contactName\") }",
            "fun run(log: (String) -> Unit) { log(\"from ${'$'}contactName\") }\nfun h() { run(log = { CallEndLog.record(ctx, it) }) }",
            "interface Env { fun record(line: String)\n}\nclass E : Env { override fun record(line: String) = CallEndLog.record(ctx, line) }\nfun k(env: Env) { env.record(\"from ${'$'}contactName\") }",
        )
        leaks.forEach { assertEquals(it, 1, Scanner.scan(it).size) }
        val safe = listOf(
            """CallEndLog.record(ctx, "literal only")""",
            "fun f(ctx: Context, t0: Long) { CallEndLog.record(ctx, \"saved ${'$'}{CallEndLog.safeName(n)} in ${'$'}{SystemClock.elapsedRealtime() - t0}ms\") }",
            "fun f(ctx: Context) {\n    val started = SystemClock.elapsedRealtime()\n    journal(\"took ${'$'}{(SystemClock.elapsedRealtime() - started) / 1000}s\")\n}",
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
