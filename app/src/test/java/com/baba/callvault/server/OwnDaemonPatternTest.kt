package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W3-G13 §4.1: the launcher's adb-shell scan and clear find only THIS app's daemon. The pattern is checked here as a regular
 * expression over the same sample command lines `pgrep -f` sees (it uses only `.*`, an escaped dot and a bracket, which mean the same
 * in basic and extended syntax).
 */
class OwnDaemonPatternTest {

    private val app = "com.baba.callvault"
    private val regex = Regex(OwnDaemonPattern.pgrepPattern(app))
    private val fqcn = "com.baba.callvault.server.RecorderServer"

    private fun matches(cmdline: String) = regex.containsMatchIn(cmdline)

    @Test
    fun our_daemon_and_our_launcher_shell_match() {
        assertTrue(matches("app_process / $fqcn /data/app/~~r4nd==/com.baba.callvault-AbC==/base.apk"))
        assertTrue(matches("app_process / $fqcn /data/app/com.baba.callvault-1/base.apk com.baba.callvault.recorder ab12"))
        assertTrue(matches("sh -c setsid sh -c 'CLASSPATH=/data/app/x/com.baba.callvault-AbC==/base.apk exec app_process / $fqcn /data/app/x/com.baba.callvault-AbC==/base.apk' & sleep 3"))
    }

    @Test
    fun another_build_of_the_app_does_not_match() {
        assertFalse(matches("app_process / $fqcn /data/app/~~r4nd==/com.baba.callvault.instrtest-xyz==/base.apk"))
        assertFalse(matches("app_process / $fqcn /data/app/x/foo-com.baba.callvault-/base.apk"))
        assertFalse(matches("app_process / $fqcn /data/app/x/base.apk"))
    }

    @Test
    fun the_command_does_not_match_itself() {
        assertFalse(matches(OwnDaemonPattern.killStale(app)))
        assertFalse(matches(OwnDaemonPattern.listDaemons(app, "cv-end")))
    }

    @Test
    fun the_dots_of_the_application_id_are_escaped() {
        assertEquals("Recorder[S]erver .*/com\\.baba\\.callvault-", OwnDaemonPattern.pgrepPattern(app))
        // A dot that was not escaped would let `comXbabaXcallvault-` match.
        assertFalse(matches("app_process / $fqcn /data/app/comXbabaXcallvault-1/base.apk"))
    }

    @Test
    fun the_commands_end_only_what_the_pattern_found_and_say_when_they_are_done() {
        val kill = OwnDaemonPattern.killStale(app)
        assertTrue(kill, kill.contains("pgrep -f '${OwnDaemonPattern.pgrepPattern(app)}'") && kill.contains("kill \$p"))
        val list = OwnDaemonPattern.listDaemons(app, "cv-end")
        assertTrue(list, list.endsWith("echo cv-end") && list.contains("/proc/\$p/cmdline"))
        assertFalse(kill + list, (kill + list).contains("pkill"))
    }
}
