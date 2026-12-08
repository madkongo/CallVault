package com.baba.callvault.system.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #543 (GitHub #97): the mic op is read with `dumpsys appops --op RECORD_AUDIO`, filtered at the source. The parser must
 * read that shape, and a read that is not an appops dump must be UNKNOWN (null), never "nothing held" (an empty list).
 */
class MicOpReportOpFilterTest {

    private fun fixture(name: String): String =
        checkNotNull(javaClass.classLoader?.getResourceAsStream(name)) { "missing fixture $name" }.bufferedReader().readText()

    @Test
    fun the_op_filtered_dump_with_a_running_shell_op_is_read_for_uid_2000_only() {
        val held = MicOpReport.heldMicOpsOrNull(fixture("dumpsys_appops_op_record_audio_shell.txt"))!!
        val shell = held.filter { it.uid == "2000" }
        assertEquals(held.toString(), 1, shell.size)
        assertEquals("com.android.shell", shell[0].pack)
        assertEquals("RECORD_AUDIO", shell[0].op)
        assertEquals("+1m41s110ms", shell[0].startedAt)
    }

    @Test
    fun an_app_uid_written_u0a137_is_never_credited_to_the_uid_above_it() {
        // Uid 2000 is listed before u0a137; the old uid pattern ignored "u0a137" so its running op was read as the shell's.
        val held = MicOpReport.heldMicOpsOrNull(fixture("dumpsys_appops_op_record_audio_shell.txt"))!!
        val app = held.single { it.pack == "com.example.voicenotes" }
        assertEquals("u0a137", app.uid)
        assertEquals(1, held.count { it.uid == "2000" })
    }

    @Test
    fun the_op_filtered_dump_with_a_running_root_op_is_read_for_uid_0_and_shell_is_not_held() {
        val held = MicOpReport.heldMicOpsOrNull(fixture("dumpsys_appops_op_record_audio_root.txt"))!!
        assertEquals(listOf("0"), held.map { it.uid })
        assertTrue(held.none { it.uid == "2000" })
    }

    @Test
    fun an_idle_op_filtered_dump_is_an_empty_list_not_unknown() {
        val idle = "Current AppOps Service state:\n  Uid 2000:\n    Package com.android.shell:\n      RECORD_AUDIO (allow): \n" +
            "        null=[\n          Access: [cch-s] 2026-12-08 12:00:00.000 (-2h) duration=+3s\n        ]\n"
        assertEquals(emptyList<MicOpReport.HeldOp>(), MicOpReport.heldMicOpsOrNull(idle))
    }

    @Test
    fun anything_that_is_not_an_appops_dump_is_unknown_never_nothing_held() {
        listOf(
            null, "", "   \n", "Unknown option: --op", "Exception occurred while executing 'appops':\njava.lang.SecurityException: denied",
            "Can't find service: appops", "usage: dumpsys [-t TIMEOUT] [--help | -l | --skip SERVICES | SERVICE [ARGS]]",
        ).forEach { assertNull("$it", MicOpReport.heldMicOpsOrNull(it)) }
    }

    // ---- round 2 (M2, L1): real OP9 captures, redacted package names ----

    @Test
    fun a_real_op9_record_audio_dump_is_valid_and_holds_nothing_when_idle() {
        val dump = fixture("dumpsys_appops_op_record_audio_op9_real.txt")
        assertTrue(MicOpReport.looksLikeAppOpsDump(dump))
        assertEquals(emptyList<MicOpReport.HeldOp>(), MicOpReport.heldMicOpsOrNull(dump))
        assertTrue(dump.contains("Uid 2000:"))
    }

    @Test
    fun a_real_op9_dump_with_no_uid_block_is_nothing_held_not_unknown() {
        val dump = fixture("dumpsys_appops_op_no_entries_op9_real.txt")
        assertTrue(dump.lines().none { it.trimStart().startsWith("Uid ") })
        assertEquals(emptyList<MicOpReport.HeldOp>(), MicOpReport.heldMicOpsOrNull(dump))
    }

    @Test
    fun a_real_op9_phone_call_microphone_dump_is_read_and_a_running_one_is_found_when_added() {
        val dump = fixture("dumpsys_appops_op_phone_call_mic_op9_real.txt")
        assertEquals(emptyList<MicOpReport.HeldOp>(), MicOpReport.heldMicOpsOrNull(dump))
        val running = dump.replace(Regex("(?m)^(\\s*)(PHONE_CALL_MICROPHONE \\(.*)$"), "$1$2\n$1  Running start at: +5s")
        assertTrue(MicOpReport.heldMicOpsOrNull(running).orEmpty().any { it.op == "PHONE_CALL_MICROPHONE" && it.uid == "1000" })
    }

    @Test
    fun isolated_and_sandbox_uids_do_not_leak_into_the_uid_above() {
        val dump = "Current AppOps Service state:\n  Uid 2000:\n    Package com.android.shell:\n      RECORD_AUDIO (allow): \n" +
            "  Uid u0i12:\n    Package com.example.iso:\n      RECORD_AUDIO (allow): \n        null=[\n          Running start at: +1s\n        ]\n" +
            "  Uid u0ai3:\n    Package com.example.sdk:\n      RECORD_AUDIO (allow): \n        null=[\n          Running start at: +2s\n        ]\n"
        assertEquals(listOf("u0i12", "u0ai3"), MicOpReport.heldMicOpsOrNull(dump)!!.map { it.uid })
    }

    @Test
    fun a_header_only_valid_dump_is_valid_and_an_error_line_is_not() {
        assertEquals(emptyList<MicOpReport.HeldOp>(), MicOpReport.heldMicOpsOrNull("Current AppOps Service state:\n  Settings:\n"))
        assertNull(MicOpReport.heldMicOpsOrNull("Error: Unknown operation string: BOGUS_OP"))
    }

    @Test
    fun the_report_names_both_ops_it_reads_and_says_when_one_could_not_be_read() {
        val idle = fixture("dumpsys_appops_op_no_entries_op9_real.txt")
        assertTrue(MicOpReport.render(idle).contains("RECORD_AUDIO and PHONE_CALL_MICROPHONE"))
        val partial = MicOpReport.render(idle, readsCallMic = false)
        assertTrue(partial, partial.contains("RECORD_AUDIO only; PHONE_CALL_MICROPHONE could not be read"))
    }
}
