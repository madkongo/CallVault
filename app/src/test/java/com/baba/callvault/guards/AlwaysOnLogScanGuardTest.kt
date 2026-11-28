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
        /** The allowlist ratchet's size when it was switched on (G12-B r2); BabApps #484 brings it to 0. */
        const val ALLOWLIST_CEILING = 415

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
     * G12-B round 2 (review S-M3): an ALLOWLIST, not a blacklist. Every expression that reaches an always-on sink's message
     * (interpolated `$x` / `${x}`, an operand of `+`, an argument of `.format(` / `String.format(`, or a local val passed by
     * name) must be one of:
     * - a string literal, or a number, Boolean, null or `if (…) "…" else "…"` of literals;
     * - `safeName(…)`, `failureClass(…)` / `describe(…)` (class and errno only), `javaClass.simpleName`, `::class.simpleName`,
     *   `SaltedKey.render(…)`;
     * - arithmetic, a comparison, `.size`, `.length`, `.count()`, a clock or pid read;
     * - a name DECLARED in the same file as a number, Boolean or one of the app's enums, or a local `val` whose initializer
     *   is itself allowed (followed three levels);
     * - an entry of [SAFE_LOG_VALUES], each with the reason it holds no person.
     * A bare `$e`, `$it`, `$t`, `$file`, `$rec`, `$entry`, any `toString()`, `.message` or `.localizedMessage` always fails.
     *
     * A heuristic over the source text, not a type checker: what it cannot prove it flags. The sites found when the
     * allowlist was switched on are in guards/AlwaysOnLogAllowlist.txt (ratchet: only down).
     */
    object Scanner {
        private val sink = Regex("""(?<!fun )(?:\b(?:CallEndLog\.record|TransportTimeline\.\w+|UsbDebuggingEvents\.record|SetupJournal\.record|DriveCopyJournal\.record)|(?<![\w])(?:\w+\.)?(?:journal|timeline))\s*\(""")
        private val context = Regex("""^(?:context|ctx|app|appContext|applicationContext|this|it\.context|requireContext\(\)|context\.applicationContext)$""")
        private val alwaysBad = Regex("""^(?:e|it|t|file|rec|entry|error|ex|throwable)$|\.toString\(\)|\.message\b|\.localizedMessage\b|\.stackTraceToString\(""")
        private val safeCall = Regex("""safeName\(|failureClass\(|CallEndLog\.describe\(|\bdescribe\((?:e|t|it|error|failure)\)|(?:\.javaClass|::class(?:\.java)?)\??\.simpleName|SaltedKey\.render\(|^DriveDiagnostics\.(?:uriTag|permission|memory|network|copierExits)\(""")
        private val numeric = Regex("""\s[-+*/%]\s|[<>]=?\s|==|!=|^!|\.size\b|\.length\b|\.count\(|\.toInt\(|\.toLong\(|\.coerce|SystemClock\.|System\.currentTimeMillis|Process\.my(?:Pid|Uid)\(|\.roundToInt|\.isEmpty\(|\.isNotEmpty\(|^-?\d+[LuU]?$|^(?:true|false|null)$|^runAttemptCount$""")
        private val literal = Regex(""""[^"$]*"""")
        private val ifElse = Regex("""^\(?if \((.*?)\)\s*(.+?)\s+else\s+(.+?)\)?$""", RegexOption.DOT_MATCHES_ALL)
        private val dotted = Regex("""^([A-Za-z_]\w*)(?:\??\.[A-Za-z_]\w*)*$""")
        private val numberTypes = setOf("Int", "Long", "Boolean", "Double", "Float", "Short", "Byte", "UInt", "ULong")

        /** The app's enum classes: a value of one is a constant name, never a person. */
        private val enums: Set<String> by lazy {
            GuardKit.mainSources().flatMap { (_, s) -> Regex("""\benum class (\w+)""").findAll(s).map { it.groupValues[1] }.toList() }.toSet()
        }

        fun scan(src: String, extraEnums: Set<String> = emptySet()): List<Hit> {
            val cl = GuardKit.clean(src)
            val fns = GuardKit.functions(cl)
            val known = enums + extraEnums + Regex("""\benum class (\w+)""").findAll(src).map { it.groupValues[1] }
            val hits = mutableListOf<Hit>()
            for (m in sink.findAll(cl.masked)) {
                val open = m.range.last
                val close = GuardKit.matching(cl.masked, open)
                if (close < 0) continue
                val wrapperParams = wrapperParams(cl, fns, open)
                for ((at, expr) in expressions(cl, fns, open, close)) {
                    if (expr.trim() in wrapperParams) continue
                    if (!safe(expr, cl.code, known, 0)) hits += cl.hit(at)
                }
            }
            return hits.distinctBy { it.line to it.text }
        }

        /**
         * Inside a `journal` or `timeline` wrapper, its own parameters: every call to the wrapper is itself a scanned sink,
         * so what the wrapper forwards was checked at each call.
         */
        private fun wrapperParams(cl: Cleaned, fns: List<Fn>, at: Int): Set<String> {
            val fn = fns.filter { at in it.bodyStart..it.bodyEnd }.minByOrNull { it.bodyEnd - it.bodyStart } ?: return emptySet()
            if (fn.name != "journal" && fn.name != "timeline") return emptySet()
            val decl = Regex("""fun\s+${fn.name}\s*\(([^)]*)\)""").findAll(cl.code.substring(0, fn.bodyStart + 1)).lastOrNull() ?: return emptySet()
            return Regex("""(\w+)\s*:""").findAll(decl.groupValues[1]).map { it.groupValues[1] }.toSet()
        }

        /** Interpolations in the call's strings and local templates, `+` operands and format arguments, with offsets. */
        private fun expressions(cl: Cleaned, fns: List<Fn>, open: Int, close: Int): List<Pair<Int, String>> {
            val out = mutableListOf<Pair<Int, String>>()
            for ((at, text) in templates(cl, fns, open, close)) {
                for (i in interpolation.findAll(text)) out += (at + i.range.first) to i.groupValues[1].ifEmpty { i.groupValues[2] }
            }
            // Operands outside strings: split the masked argument list at top-level commas and `+`.
            val masked = cl.masked.substring(open + 1, close)
            val args = splitTop(masked, ',')
            for ((k, arg) in args.withIndex()) {
                val code = cl.code.substring(open + 1 + arg.first, open + 1 + arg.last + 1).trim()
                if (k == 0 && context.matches(code) && args.size > 1) continue
                if (code.startsWith("fromCopier")) continue
                for (op in splitTop(masked.substring(arg.first, arg.last + 1), '+')) {
                    val start = open + 1 + arg.first + op.first
                    val opCode = cl.code.substring(start, open + 1 + arg.first + op.last + 1).trim()
                    if (opCode.isEmpty()) continue
                    // A bare name built in a local val is followed through that val's template above.
                    if (Regex("""^[A-Za-z_]\w*$""").matches(opCode) &&
                        Regex("""\b(?:val|var)\s+${Regex.escape(opCode)}\b[^=\n]*=\s*"""").containsMatchIn(cl.code)
                    ) continue
                    val fmt = Regex("""\.format\(|String\.format\(""").find(opCode)
                    if (fmt != null) {
                        val fo = start + (cl.code.substring(start).indexOf(fmt.value)) + fmt.value.length - 1
                        val fc = GuardKit.matching(cl.masked, fo)
                        if (fc > fo) splitTop(cl.masked.substring(fo + 1, fc), ',').forEach { r ->
                            val e = cl.code.substring(fo + 1 + r.first, fo + 1 + r.last + 1).trim()
                            if (!e.startsWith("\"")) out += (fo + 1 + r.first) to e
                        }
                        continue
                    }
                    if (opCode.startsWith("\"")) continue
                    out += start to opCode
                }
            }
            return out
        }

        /** Ranges of [s] split at [sep] outside brackets. */
        private fun splitTop(s: String, sep: Char): List<IntRange> {
            val out = mutableListOf<IntRange>()
            var depth = 0
            var from = 0
            for (i in s.indices) {
                when (s[i]) {
                    '(', '[', '{' -> depth++
                    ')', ']', '}' -> depth--
                    sep -> if (depth == 0 && (sep != '+' || (i > 0 && s[i - 1] == ' ' && i + 1 < s.length && s[i + 1] == ' '))) {
                        out += from until i
                        from = i + 1
                    }
                }
            }
            out += from until s.length
            return out.filter { r -> r.last >= r.first && s.substring(r.first, r.last + 1).isNotBlank() }
        }

        private fun safe(raw: String, code: String, enums: Set<String>, depth: Int): Boolean {
            val e = raw.trim().removeSurrounding("(", ")").trim()
            if (e.isEmpty()) return true
            if (alwaysBad.containsMatchIn(e)) return false
            if (e in SAFE_LOG_VALUES) return true
            if (literal.matches(e) || safeCall.containsMatchIn(e) || numeric.containsMatchIn(e)) return true
            if (" ?: " in e) return e.split(" ?: ").all { safe(it, code, enums, depth) }
            ifElse.matchEntire(e)?.let { return safe(it.groupValues[2], code, enums, depth) && safe(it.groupValues[3], code, enums, depth) }
            val m = dotted.matchEntire(e) ?: return false
            val name = if ('.' in e) e.split('.', '?').last { it.isNotEmpty() } else m.groupValues[1]
            if (name == "name" && '.' in e) return enums.any { code.contains(Regex("""\b${Regex.escape(e.substringBefore('.').substringBefore('?'))}\s*:\s*$it\b""")) }
            Regex("""\b(?:val|var)\s+${Regex.escape(name)}\s*:\s*([\w.]+)""").find(code)?.let { if (isSafeType(it.groupValues[1], enums)) return true }
            Regex("""[(,]\s*(?:val\s+|var\s+)?${Regex.escape(name)}\s*:\s*([\w.]+)""").find(code)?.let { if (isSafeType(it.groupValues[1], enums)) return true }
            val init = Regex("""\b(?:val|var)\s+${Regex.escape(name)}\b[^=\n]*=\s*(.+)""").find(code)?.groupValues?.get(1)?.trim()
            if (init != null && depth < 3) {
                if (numeric.containsMatchIn(init)) return true
                Regex("""^([A-Z]\w*)\.[A-Z_][A-Z0-9_]*\b""").find(init)?.let { if (it.groupValues[1] in enums) return true }
                if (init.startsWith("\"") && !init.startsWith("\"\"\"")) {
                    val body = init.substring(1, init.indexOf('"', 1).let { if (it < 0) init.length else it })
                    if (interpolation.findAll(body).all { safe(it.groupValues[1].ifEmpty { it.groupValues[2] }, code, enums, depth + 1) }) return true
                }
            }
            return false
        }

        private fun isSafeType(type: String, enums: Set<String>): Boolean = type.substringAfterLast('.').let { it in numberTypes || it in enums }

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

    @Test
    fun noNewRiskyValueInAnAlwaysOnLine() = GuardKit.ratchet(
        "AlwaysOnLogAllowlist",
        "G12-B r2 (S-M3): an always-on sink line carries a value the allowlist cannot prove holds no person (not a literal, safeName, a class name, a number, Boolean or enum, or a SAFE_LOG_VALUES entry).",
        GuardKit.mainSources().associate { (p, s) -> p to Scanner.scan(s) },
        "Fix: log safeName(x), failureClass(e), the enum or the count it stands for; or add the expression to SAFE_LOG_VALUES with the reason it holds no person.",
    )

    /**
     * BabApps #484 (G12-B2, the sweep that brings the allowlist ratchet to 0 before 2.5.2): the ratchet file never grows
     * (at most [ALLOWLIST_CEILING] sites in all), and every entry is exact: a file listed must exist and still have exactly
     * its count, so a site fixed in the sweep must also leave the file. Prints what is left, grouped by package, so the
     * sweep can be split.
     */
    @Test
    fun theAllowlistRatchetNeverGrowsAndHasNoStaleEntry() {
        val baseline = GuardKit.readBaseline("AlwaysOnLogAllowlist")
        val total = baseline.values.sumOf { it.first }
        assertTrue("the allowlist ratchet grew to $total sites (ceiling $ALLOWLIST_CEILING)", total <= ALLOWLIST_CEILING)
        val found = GuardKit.mainSources().associate { (p, s) -> p to Scanner.scan(s).size }
        val stale = baseline.filter { (path, v) -> found[path] != v.first }
            .map { (path, v) -> "$path: listed ${v.first}, found ${found[path] ?: "no such file"}" }
        assertEquals("stale entries in guards/AlwaysOnLogAllowlist.txt (lower or remove them)", emptyList<String>(), stale)
        val byPackage = baseline.entries.groupBy { it.key.substringBeforeLast('/', "(root)") }
            .mapValues { (_, v) -> v.sumOf { it.value.first } to v.size }
            .toSortedMap()
        println("AlwaysOnLogAllowlist: $total sites left in ${baseline.size} files (BabApps #484)")
        byPackage.forEach { (pkg, n) -> println("  $pkg: ${n.first} sites in ${n.second} files") }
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
        assertEquals(listOf(2), Scanner.scan(bad).map { it.line })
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
