package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G-4, scan half (BabApps #402): AlwaysOnLogPrivacyTest proves what the redactor removes; a contact name written on its
 * own cannot be found by pattern, so this scan stops it at the call. A string passed to an always-on sink may not
 * interpolate an exception message or a value named like a person, a number, a network or a place unless the value is
 * wrapped in CallEndLog.describe(e) or safeName(x). Ratchet per file; a value that is really an enum or a constant is a
 * baseline line with that reason.
 */
class AlwaysOnLogScanGuardTest {

    object Scanner {
        private val sink = Regex("""\b(?:CallEndLog\.record|TransportTimeline\.\w+|UsbDebuggingEvents\.record|SetupJournal\.record)\s*\(""")
        private val interpolation = Regex("""\$\{([^}]*)\}|\$([A-Za-z_]\w*)""")
        private val risky = Regex("""(?i)\.message|\.localizedMessage|name|number|contact|caller|display|ssid|uri|path""")

        fun scan(src: String): List<Hit> {
            val cl = GuardKit.clean(src)
            val hits = mutableListOf<Hit>()
            val fns = GuardKit.functions(cl)
            for (m in sink.findAll(cl.masked)) {
                val open = m.range.last
                val close = GuardKit.matching(cl.masked, open)
                if (close < 0) continue
                val args = cl.code.substring(open, close)
                for (i in interpolation.findAll(args)) {
                    val expr = i.groupValues[1].ifEmpty { i.groupValues[2] }
                    if (expr.contains("describe(") || expr.contains("safeName(")) continue
                    if (risky.containsMatchIn(expr)) hits += cl.hit(open + i.range.first)
                }
                // A line built in a local val and passed by name (same function): its template is what reaches the file.
                for ((declAt, template) in GuardKit.localTemplates(cl, fns, open, cl.masked.substring(open, close))) {
                    for (i in interpolation.findAll(template)) {
                        val expr = i.groupValues[1].ifEmpty { i.groupValues[2] }
                        if (expr.contains("describe(") || expr.contains("safeName(")) continue
                        if (risky.containsMatchIn(expr)) hits += cl.hit(declAt + i.range.first)
                    }
                }
            }
            return hits.distinctBy { it.line to it.text }
        }
    }

    @Test
    fun noNewRiskyValueInAnAlwaysOnLine() = GuardKit.ratchet(
        "AlwaysOnLogValues",
        "G-4: an always-on sink line interpolates .message or a name / number / ssid / uri / path value without describe() or safeName().",
        GuardKit.mainSources().associate { (p, s) -> p to Scanner.scan(s) },
        "Fix: wrap the value in CallEndLog.describe(e) or CallEndLog.safeName(x), or log the enum or constant it stands for.",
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

    @Test
    fun followsALocalValPassedToTheSink() {
        val bad = "fun f(ctx: Context, contactName: String) {\n    val line = \"from ${'$'}contactName\"\n    CallEndLog.record(ctx, line)\n}"
        val good = "fun f(ctx: Context, contactName: String) {\n    val line = \"from ${'$'}{CallEndLog.safeName(contactName)}\"\n    CallEndLog.record(ctx, line)\n}"
        assertEquals(listOf(2), Scanner.scan(bad).map { it.line })
        assertEquals(0, Scanner.scan(good).size)
    }
}
