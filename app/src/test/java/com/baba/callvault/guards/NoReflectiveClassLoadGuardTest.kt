package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B2 guard 3 (BabApps #484, owner decision A): a class loaded by a name that is a string (`Class.forName(`, `.loadClass(`)
 * lets text choose what runs, and a log line that names it prints a class the app did not declare. Every call in `:app` main
 * is a row in guard-sites/ReflectiveClassLoad.tsv (`path TAB the call TAB reason`); today's rows are the hidden framework
 * classes the privileged host reaches by reflection. A new call fails; the ceiling only goes down.
 */
class NoReflectiveClassLoadGuardTest {

    companion object {
        /** The rows of ReflectiveClassLoad.tsv today. Only ever lowered. */
        const val CEILING = 69

        private val CALL = Regex("""\bClass\.forName\s*\(|\.loadClass\s*\(""")

        fun sites(path: String, src: String): List<Pair<String, String>> =
            SiteRows.calls(src, CALL).map { (call, line) -> "$path\t$call" to "$path:$line: $call" }
    }

    @Test
    fun noClassIsLoadedByAStringName() {
        val found = GuardKit.mainSources().flatMap { (p, s) -> sites(p, s) }
        SiteRows.check(
            "ReflectiveClassLoad", CEILING, found, { it.length >= 10 }, "a reason (at least 10 characters)",
            "G12-B2: Class.forName( / .loadClass( in main. Reach the class through its type, or add a row with the reason it cannot be.",
        )
    }

    @Test
    fun bothFormsTrip() {
        val sample = "val a = Class.forName(\"x.Y\")\nval b = loader.loadClass(name)\n// Class.forName(\"c\")\n"
        assertEquals(listOf("sample.kt\tClass.forName(\"x.Y\")", "sample.kt\t.loadClass(name)"), sites("sample.kt", sample).map { it.first })
        assertTrue(SiteRows.problems("S", emptyList(), 0, sites("sample.kt", sample), { true }, "x").size == 2)
    }
}
