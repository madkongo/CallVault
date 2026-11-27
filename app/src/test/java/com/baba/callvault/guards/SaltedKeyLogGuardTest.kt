package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * G12-B0 (brief correction 6; brief check item 6): no log line may print a salted key, a digest or a hash except through
 * `SaltedKey.render`, which writes the `k:<16 hex>` form the redactor protects (and never the raw value). Baseline zero:
 * a later batch that logs a raw hash fails here, not in a user's report.
 *
 * Scanned: AppLogger calls and the always-on sinks, plus a line built in a local val and passed by name (the same
 * reach as AlwaysOnLogScanGuardTest). A hash printed through a helper's return value (`lines()` building a list) is not
 * followed; those sites are converted by hand and listed in the batch report.
 */
class SaltedKeyLogGuardTest {

    object Scanner {
        private val sink = Regex(
            """\b(?:AppLogger\.[vdiwe]|CallEndLog\.record|TransportTimeline\.\w+|UsbDebuggingEvents\.record|SetupJournal\.record|DriveCopyJournal\.record)\s*\(""",
        )
        private val interpolation = Regex("""\$\{([^}]*)\}|\$([A-Za-z_]\w*)""")
        private val riskyName = Regex("""(?i)hash|digest|fingerprint|sha\d*\b|salted|bssidKey|keyHex|\.take\(16\)""")

        /** A literal prefix of at most 10 characters: shorter than a bare MAC (12), an id (16) and a salted key. */
        private val shortPrefix = Regex("""\.take\((?:[0-9]|10)\)$""")

        fun scan(src: String): List<Hit> {
            val cl = GuardKit.clean(src)
            val hits = mutableListOf<Hit>()
            val fns = GuardKit.functions(cl)
            for (m in sink.findAll(cl.masked)) {
                val open = m.range.last
                val close = GuardKit.matching(cl.masked, open)
                if (close < 0) continue
                hits += risky(cl, cl.code.substring(open, close), open)
                for ((declAt, template) in GuardKit.localTemplates(cl, fns, open, cl.masked.substring(open, close))) {
                    hits += risky(cl, template, declAt)
                }
            }
            return hits.distinctBy { it.line to it.text }
        }

        private fun risky(cl: Cleaned, text: String, at: Int): List<Hit> = interpolation.findAll(text)
            .filter { i ->
                val expr = i.groupValues[1].ifEmpty { i.groupValues[2] }
                !expr.contains("SaltedKey.render(") && !shortPrefix.containsMatchIn(expr.trim()) && riskyName.containsMatchIn(expr)
            }
            .map { cl.hit(at + it.range.first) }
            .toList()
    }

    @Test
    fun noLogLinePrintsARawHash() = GuardKit.ratchet(
        "SaltedKeyLog",
        "G12-B0: a log line interpolates a hash, digest or fingerprint without SaltedKey.render().",
        GuardKit.mainSources().associate { (p, s) -> p to Scanner.scan(s) },
        "Fix: print SaltedKey.render(value), which writes k:<16 hex> (protected by the redactor) and never the value itself.",
    )

    @Test
    fun flagsARawHashAndAcceptsARenderedOne() {
        assertEquals(1, Scanner.scan("""AppLogger.i(TAG, "profile ${'$'}{profile.hash()}")""").size)
        assertEquals(1, Scanner.scan("""UsbDebuggingEvents.record(ctx, "key ${'$'}bssidKey")""").size)
        assertEquals(1, Scanner.scan("""CallEndLog.record(ctx, "id ${'$'}{digest.take(16)}")""").size)
        assertEquals(1, Scanner.scan("""DriveCopyJournal.record(ctx, "folder ${'$'}{uri.hashCode()}")""").size)
        assertEquals(0, Scanner.scan("""AppLogger.w(TAG, "mismatch ${'$'}{actualHash.take(10)}")""").size)
        assertEquals(1, Scanner.scan("""AppLogger.w(TAG, "mismatch ${'$'}{actualHash.take(11)}")""").size)
        // Kotlin r2 L1: 12 bare hex is a MAC to the redactor now, so a kept digest prefix is at most 10.
        assertEquals(1, Scanner.scan("""AppLogger.w(TAG, "mismatch ${'$'}{actualHash.take(12)}")""").size)
        assertEquals(0, Scanner.scan("""AppLogger.i(TAG, "profile ${'$'}{SaltedKey.render(profile.hash(), salt)}")""").size)
        assertEquals(0, Scanner.scan("""AppLogger.i(TAG, "mode ${'$'}mode")""").size)
    }

    @Test
    fun followsALocalValPassedToTheSink() {
        val bad = "fun f(ctx: Context, h: String) {\n    val line = \"id ${'$'}{fingerprint}\"\n    CallEndLog.record(ctx, line)\n}"
        assertEquals(listOf(2), Scanner.scan(bad).map { it.line })
    }

    /**
     * Security R2: the recorder process (server/) has no per-install salt, so it may not produce a `k:` key at all. A key
     * made there would be unsalted, and a low-entropy value (a MAC, a number) could be tested offline.
     */
    @Test
    fun theRecorderProcessNeverRendersAKey() {
        val hits = GuardKit.mainSources().filter { (p, _) -> p.startsWith("server/") || p.contains("/server/") }
            .flatMap { (p, s) -> GuardKit.clean(s).let { cl -> RENDER.findAll(cl.masked).map { "$p:${cl.lineOf(it.range.first)}" }.toList() } }
        assertEquals(emptyList<String>(), hits)
        assertEquals(1, RENDER.findAll("val k = SaltedKey.render(mac, salt)").count())
    }

    private companion object {
        val RENDER = Regex("""\bSaltedKey\.render\s*\(""")
    }
}
