package com.baba.callvault.guards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A size ratchet (C182, BabApps #329). Eleven-plus main files are over 800 lines and 2.5.2 does not split them (the owner's
 * decision: a split now collides with every open batch). This guard only stops them growing.
 *
 * Every main-source Kotlin or Java file over [LIMIT] lines must be listed in guards/FileSize.txt with its line count as the
 * ceiling. A listed file may not go above its ceiling; an unlisted file may not pass [LIMIT]. Shrinking is always allowed:
 * the test prints the new smaller count, and `./gradlew tightenGuardBaselines` lowers the baseline (a count is never raised).
 * The post-release split plan is in the archive report g15-d-split-map.md.
 */
class FileSizeGuardTest {

    @Test
    fun noFileOverTheLimitGrowsAndNoNewFilePassesIt() {
        val sizes = oversizedFiles()
        assertTrue("the scan found no file over $LIMIT lines; is it still reading the sources?", sizes.isNotEmpty() || GuardKit.readBaseline(BASELINE).isEmpty())
        val baseline = GuardKit.readBaseline(BASELINE)
        // Seed and tighten modes are the kit's: it counts one hit per line, so the count is the file's line count.
        if (System.getProperty("guards.mode").orEmpty().isNotEmpty()) {
            GuardKit.ratchet(BASELINE, HEADER, sizes.mapValues { (_, n) -> List(n) { Hit(it + 1, "") } }, ADVICE)
            return
        }
        val problems = problems(sizes, baseline)
        val shrunk = baseline.filter { (file, v) -> (sizes[file] ?: 0) < v.first }
        shrunk.forEach { (file, v) ->
            println("FileSizeGuard: $file is now ${sizes[file] ?: "under $LIMIT"} lines (baseline ${v.first}); run ./gradlew tightenGuardBaselines to lower the baseline")
        }
        assertTrue("$HEADER\n$ADVICE\n" + problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun aNewFileOverTheLimitIsCaught() {
        val problems = problems(mapOf("a/New.kt" to LIMIT + 1), emptyMap())
        assertEquals(1, problems.size)
        assertTrue(problems.single(), "a/New.kt" in problems.single())
    }

    @Test
    fun aFileExactlyAtTheLimitIsAllowed() {
        assertTrue(problems(mapOf("a/New.kt" to LIMIT), emptyMap()).isEmpty())
    }

    @Test
    fun aListedFileOneLineOverItsCeilingIsCaught() {
        val baseline = mapOf("a/Big.kt" to (1000 to "why"))
        assertEquals(1, problems(mapOf("a/Big.kt" to 1001), baseline).size)
        assertTrue(problems(mapOf("a/Big.kt" to 1000), baseline).isEmpty())
        assertTrue(problems(mapOf("a/Big.kt" to 900), baseline).isEmpty())
    }

    private fun problems(sizes: Map<String, Int>, baseline: Map<String, Pair<Int, String>>): List<String> =
        sizes.mapNotNull { (file, lines) ->
            val ceiling = baseline[file]?.first
            when {
                ceiling == null && lines > LIMIT -> "$file: $lines lines, a new file over $LIMIT; split it, or list it in guards/$BASELINE.txt with a reason"
                ceiling != null && lines > ceiling -> "$file: $lines lines, ceiling $ceiling; move code out of it instead of adding to it"
                else -> null
            }
        }.sorted()

    /** Path (relative to the callvault package) -> line count, for every main Kotlin or Java file over [LIMIT] lines. */
    private fun oversizedFiles(): Map<String, Int> = GuardKit.mainRoot.walkTopDown()
        .filter { it.isFile && (it.name.endsWith(".kt") || it.name.endsWith(".java")) }
        .map { it.relativeTo(GuardKit.mainRoot).path to it.readLines().size }
        .filter { it.second > LIMIT }
        .toMap()

    private companion object {
        const val LIMIT = 800
        const val BASELINE = "FileSize"
        const val HEADER = "FILE_SIZE: a main-source Kotlin/Java file over $LIMIT lines may not grow past its listed line count, and a new file may not pass $LIMIT (C182, BabApps #329)."
        const val ADVICE = "No file split is planned for 2.5.2 (owner decision); a group that must grow a listed file first moves code out of it."
    }
}
