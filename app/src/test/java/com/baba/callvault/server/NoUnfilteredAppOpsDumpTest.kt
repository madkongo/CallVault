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

    /** Code lines (not comments) that would run `dumpsys appops` without `--op`, or name the removed unfiltered key. */
    private fun offenders(source: String): List<String> = source.lineSequence().map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("*") && !it.startsWith("//") && !it.startsWith("/*") }
        .filter {
            it.contains("\"appops_all\"") ||
                Regex("""(?<!`)dumpsys appops(?!\s+--op)""").containsMatchIn(it) ||
                Regex("""DUMPSYS,\s*"appops"(?!,\s*"--op")""").containsMatchIn(it)
        }.toList()

    @Test
    fun the_scan_trips_on_every_shape_of_an_unfiltered_read() {
        assertEquals(1, offenders("""    "appops_all" -> arrayOf(DUMPSYS, "appops")""").size)
        assertEquals(1, offenders("""val c = "dumpsys appops | grep -E 'Uid'" """).size)
        assertEquals(1, offenders("""arrayOf(DUMPSYS, "appops")""").size)
        assertEquals(1, offenders("""service.diagnosticDump("appops_all", null)""").size)
    }

    @Test
    fun the_scan_passes_the_filtered_read_and_comments() {
        assertEquals(0, offenders("""arrayOf(DUMPSYS, "appops", "--op", "RECORD_AUDIO")""").size)
        assertEquals(0, offenders("""val c = "dumpsys appops --op RECORD_AUDIO" """).size)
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
        assertEquals(null, DiagnosticDumps.commandFor("appops_all", null))
    }
}
