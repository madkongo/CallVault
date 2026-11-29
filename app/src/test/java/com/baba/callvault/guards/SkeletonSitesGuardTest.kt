package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B2 guard 1 (BabApps #484, design W3-G12B2 §6.3, owner decision A): `Arg.skeleton(` and `Arg.systemLine(` keep another process's free text as
 * a skeleton (systemLine: foreign logcat text, kind SYSLINE). That is right only for text that is really foreign, so every call of either in `:app` main is a row in
 * guard-sites/SkeletonSites.tsv (`path TAB the call TAB reason`), and the reason names the source: `foreign:<source>`
 * (foreign:dumpsys, foreign:android-exception). A call of OUR OWN text (a fixed word, our reason string) is not foreign: it
 * is `pre-existing: <batch>` until that batch gives it a template of its own. A new, unlisted call fails; the ceiling only
 * goes down, and the row count equals it. This is the F-end ratchet on skeleton call counts.
 */
class SkeletonSitesGuardTest {

    companion object {
        /** The rows of SkeletonSites.tsv today. Only ever lowered. */
        const val CEILING = 32

        private val CALL = Regex("""\bArg\.(?:skeleton|systemLine)\s*\(""")
        private val REASON = Regex("""foreign:[a-z][a-z0-9-]*|pre-existing: \S.*""")

        /** The sites of [src] as `path TAB call`, with their line. */
        fun sites(path: String, src: String): List<Pair<String, String>> =
            SiteRows.calls(src, CALL).map { (call, line) -> "$path\t$call" to "$path:$line: $call" }
    }

    @Test
    fun everySkeletonCallIsAListedForeignSource() {
        val found = GuardKit.mainSources().flatMap { (p, s) -> sites(p, s) }
        assertTrue("the scan found almost nothing (${found.size})", found.size > 10)
        SiteRows.check(
            "SkeletonSites", CEILING, found, { REASON.matches(it) }, "foreign:<source> or pre-existing: <batch>",
            "G12-B2: Arg.skeleton( / Arg.systemLine( keep foreign text. Use a typed Arg (code, cls, count ...) or add a row with foreign:<source>.",
        )
    }

    @Test
    fun anUnlistedSkeletonCallTrips() {
        val sample = "fun f(why: String) = SafeLine.of(X.Y,\n    Arg.skeleton(why))\nfun g(r: String) = Arg.systemLine(r, 1, ids)\n// Arg.skeleton(commented)\n"
        val sites = sites("sample.kt", sample)
        assertEquals(listOf("sample.kt\tArg.skeleton(why)", "sample.kt\tArg.systemLine(r, 1, ids)"), sites.map { it.first })
        val problems = SiteRows.problems("S", emptyList(), 0, sites, { true }, "x")
        assertTrue(problems.toString(), problems.any { it.startsWith("NEW site") })
    }

    @Test
    fun aStaleRowAndABadReasonTrip() {
        val rows = listOf(SiteRows.Row("a.kt\tArg.skeleton(x)", "because"))
        val p = SiteRows.problems("S", rows, 1, emptyList(), { REASON.matches(it) }, "foreign:<source>")
        assertTrue(p.toString(), p.any { it.startsWith("STALE") } && p.any { "must be" in it })
    }

    @Test
    fun slackBetweenRowsAndCeilingTrips() {
        val rows = listOf(SiteRows.Row("a.kt\tArg.skeleton(x)", "foreign:dumpsys"))
        val found = listOf("a.kt\tArg.skeleton(x)" to "a.kt:1")
        assertTrue(SiteRows.problems("S", rows, 1, found, { true }, "x").isEmpty())
        val p = SiteRows.problems("S", rows, 3, found, { true }, "x")
        assertTrue(p.toString(), p.any { "must be equal" in it })
    }
}
