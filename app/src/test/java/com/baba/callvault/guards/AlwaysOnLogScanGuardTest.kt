package com.baba.callvault.guards

import org.junit.Assert.assertEquals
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

    object Scanner {
        private val sink = Regex("""\b(?:$ALWAYS_ON_SINKS)\s*\(""")
        private val risky = Regex("""(?i)\.message|\.localizedMessage|name|number|contact|caller|display|ssid|uri|path""")

        /** A boolean or a count says nothing of a person: `x != null`, `names.size`, `a.size - b.size`. */
        private val booleanOrCount = Regex("""(?:[!=]=\s*null|\.isEmpty\(\)|\.isNotEmpty\(\))\s*$|^[\w.?]+\.size(?:\s*[-+]\s*[\w.?]+\.size)*\s*$""")

        fun scan(src: String): List<Hit> {
            val (cl, found) = interpolations(src, sink)
            return found.filter { (at, raw) ->
                val expr = raw.trim()
                // A value in single quotes ('$name') is how this code quotes a recording's name in a line.
                val quoted = cl.code.getOrNull(at - 1) == '\''
                !expr.contains("describe(") && !expr.contains("safeName(") && !className.containsMatchIn(expr) &&
                    !knownSafe.containsMatchIn(expr) && !booleanOrCount.containsMatchIn(expr) && (quoted || risky.containsMatchIn(expr))
            }.map { cl.hit(it.first) }.distinctBy { it.line to it.text }
        }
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
            arithmetic.containsMatchIn(expr) || className.containsMatchIn(expr.trim()) ||
                Regex("""[A-Za-z_]\w*""").findAll(expr).any { w -> camel.findAll(w.value).any { measurementWord.matches(it.value) } }
    }

    @Test
    fun noNewRiskyValueInAnAlwaysOnLine() = GuardKit.ratchet(
        "AlwaysOnLogValues",
        "G-4: an always-on sink line interpolates .message or a name / number / ssid / uri / path value without describe() or safeName().",
        GuardKit.mainSources().associate { (p, s) -> p to Scanner.scan(s) },
        "Fix: wrap the value in CallEndLog.describe(e) or CallEndLog.safeName(x), or log the enum or constant it stands for.",
    )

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
        assertEquals(0, Scanner.scan("""CallEndLog.record(ctx, "mode ${'$'}mode")""").size)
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
        assertEquals(0, Scanner.scan("""obj.journal(ctx, "x ${'$'}name")""").size)
        assertEquals(1, Scanner.scan("""timeline(context, "recorder bring-up for ${'$'}contactName")""").size)
        assertEquals(0, Scanner.scan("""journal("listed ${'$'}{listing.names.size} entries, set=${'$'}{driveFolderUri != null}")""").size)
        assertEquals(1, Scanner.scan("""journal("listed ${'$'}{listing.names.first()}")""").size)
        assertEquals(1, Scanner.scan("""journal(context, "nothing re-linked: '${'$'}shownFrom'")""").size)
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
