package com.baba.callvault.guards

import org.junit.Assert.assertTrue
import org.junit.Test

/** Every line of every guard baseline is `path count # reason` with a reason (BabApps #402): an exception without a why is a hole. */
class GuardBaselineFormatTest {

    private val line = Regex("""^\S+ [1-9]\d* # \S.*$""")

    @Test
    fun everyBaselineLineHasACountAndAReason() {
        val files = GuardKit.baselineDir.listFiles { f -> f.extension == "txt" }.orEmpty().sortedBy { it.name }
        assertTrue("no baseline files found in ${GuardKit.baselineDir}", files.isNotEmpty())
        val bad = files.flatMap { f ->
            f.readLines().withIndex().filter { (_, l) -> l.isNotBlank() && !l.startsWith("#") && !line.matches(l) }
                .map { (i, l) -> "${f.name}:${i + 1}: $l" }
        }
        assertTrue("Baseline lines must be 'path count # reason' with a positive count and a reason:\n${bad.joinToString("\n")}", bad.isEmpty())
    }

    @Test
    fun everyBaselinePathExists() {
        val missing = GuardKit.baselineDir.listFiles { f -> f.extension == "txt" }.orEmpty().flatMap { f ->
            f.readLines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.substringBefore(' ') }
                .filter { !java.io.File(GuardKit.rootOf(f.nameWithoutExtension), it).isFile }.map { "${f.name}: $it" }
        }
        assertTrue("Baseline names a file that does not exist (run tightenGuardBaselines):\n${missing.joinToString("\n")}", missing.isEmpty())
    }
}
