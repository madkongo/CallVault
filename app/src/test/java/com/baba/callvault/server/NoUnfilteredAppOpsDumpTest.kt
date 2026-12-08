package com.baba.callvault.server

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #543 (GitHub #97): an unfiltered `dumpsys appops` holds AppOpsService's global lock for 3.6-4.2 s on a phone with a
 * large dump and freezes touch and TalkBack. Nothing that runs after a call, on a timer or while idle may run one, and the
 * unfiltered key "appops_all" is gone. This scans the production sources.
 */
class NoUnfilteredAppOpsDumpTest {

    private val srcRoot = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }

    private val unfilteredShapes = listOf(
        Regex("\"appops_all\"", RegexOption.IGNORE_CASE),
        // `dumpsys appops ...` in one string, in any case ("$DUMPSYS appops | grep", the form behind GitHub #97), not followed by --op.
        Regex("(?<!`)dumpsys\\s+appops(?!\\s+--op)", RegexOption.IGNORE_CASE),
        // "appops" as an argument after a dumpsys token, or as a constant, not followed by the "--op" argument.
        Regex("(?:dumpsys[^\"]*\"?\\s*,\\s*|=\\s*)\"appops\"(?!\\s*,\\s*\"--op\")", RegexOption.IGNORE_CASE),
    )

    /** Code lines (not comments) that would run `dumpsys appops` without `--op`, or name the removed unfiltered key. */
    private fun offenders(source: String): List<String> = source.lineSequence().map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("*") && !it.startsWith("//") && !it.startsWith("/*") }
        .filter { line -> unfilteredShapes.any { it.containsMatchIn(line) } }.toList()

    @Test
    fun the_scan_trips_on_every_shape_of_an_unfiltered_read() {
        listOf(
            """    "appops_all" -> arrayOf(DUMPSYS, "appops")""",
            """val c = "dumpsys appops | grep -E 'Uid'" """,
            """arrayOf(DUMPSYS, "appops")""",
            """service.diagnosticDump("appops_all", null)""",
            // the exact line GitHub #97 is about (16540d719 DiagnosticDumps.kt): upper-case constant inside a shell string
            """            "${'$'}DUMPSYS appops | grep -E '^[[:space:]]*(Uid [0-9]+:|Package |[A-Z_]+ \\(|Running start at:)'",""",
            """arrayOf("/system/bin/dumpsys", "appops")""",
            """val APPOPS_SVC = "appops"; arrayOf(DUMPSYS, APPOPS_SVC)""",
            """dump(context, "x", "DUMPSYS APPOPS")""",
        ).forEach { assertEquals(it, 1, offenders(it).size) }
    }

    @Test
    fun the_scan_passes_the_filtered_read_and_comments() {
        assertEquals(0, offenders("""arrayOf(DUMPSYS, "appops", "--op", "RECORD_AUDIO")""").size)
        assertEquals(0, offenders("""val c = "dumpsys appops --op RECORD_AUDIO" """).size)
        assertEquals(0, offenders(""""appops_mic" -> arrayOf(DUMPSYS, "appops", "--op", "RECORD_AUDIO")""").size)
        assertEquals(0, offenders(" * `dumpsys appops` marks a running op").size)
        assertEquals(0, offenders("// dumpsys appops is heavy").size)
    }

    @Test
    fun no_production_source_runs_an_unfiltered_dumpsys_appops() {
        val found = srcRoot.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .flatMap { f -> offenders(f.readText()).map { "${f.name}: $it" } }.toList()
        assertTrue(found.toString(), found.isEmpty())
    }

    @Test
    fun the_appops_mic_dump_is_the_op_filtered_dumpsys_run_directly() {
        assertEquals(
            listOf("/system/bin/dumpsys", "appops", "--op", "RECORD_AUDIO"),
            DiagnosticDumps.commandFor("appops_mic", null)!!.toList(),
        )
        assertEquals(
            listOf("/system/bin/dumpsys", "appops", "--op", "PHONE_CALL_MICROPHONE"),
            DiagnosticDumps.commandFor("appops_call_mic", null)!!.toList(),
        )
        assertEquals(null, DiagnosticDumps.commandFor("appops_all", null))
    }
}
