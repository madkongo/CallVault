package com.baba.callvault.integrations.scrcpy

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * W3-G13 §4.2 (N2-045): the adb-shell clear of leftover scrcpy servers. The real command is run by a real `sh` over a fake `/proc` with
 * a stand-in `pgrep` (the list of pids) and `kill` (records the pids), so what it does with each server's CLASSPATH is the real shell's.
 */
class OwnScrcpyKillTest {

    private lateinit var proc: File
    private val appDir = "/storage/emulated/0/Android/data/com.baba.callvault/files"

    @Before
    fun setUp() {
        proc = Files.createTempDirectory("kproc").toFile()
    }

    @After
    fun tearDown() {
        proc.deleteRecursively()
    }

    private fun server(pid: Int, classpath: String?, readable: Boolean = true) {
        val dir = File(proc, "$pid").apply { mkdirs() }
        if (!readable) return
        File(dir, "environ").writeText(listOfNotNull("PATH=/system/bin", classpath?.let { "CLASSPATH=$it" }, "ANDROID_DATA=/data").joinToString("\u0000", postfix = "\u0000"))
    }

    /** The pids the command ended, with every pid [pids] offered to it (what `pgrep -f` found). */
    private fun run(pids: List<Int>): List<Int> {
        val command = OwnScrcpyKill.command(appDir, proc.absolutePath)
        assertNotNull(command)
        val script = "pgrep() { printf '%s\\n' ${pids.joinToString(" ")}; }; kill() { echo \"killed \$1\"; }; $command"
        val p = ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue("the command ends", p.waitFor(20, TimeUnit.SECONDS))
        return out.lines().filter { it.startsWith("killed ") }.map { it.removePrefix("killed ").trim().toInt() }
    }

    @Test
    fun only_a_server_run_from_our_jar_is_ended() {
        server(101, "$appDir/scrcpy-3.3.4-server.jar")
        server(102, "/data/local/tmp/cv-scrcpy-3.3.4-0123456789ab.bin")
        server(103, "/data/local/tmp/cv-scrcpy.bin")
        server(104, "/data/local/tmp/scrcpy-server.jar") // a desktop-style scrcpy the user started over adb
        server(105, "/storage/emulated/0/Android/data/com.example.other/files/scrcpy-3.3.4-server.jar")
        assertEquals(listOf(101, 102, 103), run(listOf(101, 102, 103, 104, 105)))
    }

    @Test
    fun an_unreadable_environment_or_a_missing_classpath_is_not_ended() {
        server(201, "/data/local/tmp/cv-scrcpy.bin", readable = false)
        server(202, null)
        assertEquals(emptyList<Int>(), run(listOf(201, 202)))
    }

    @Test
    fun a_list_of_entries_a_nested_path_or_a_traversal_is_not_ended() {
        server(301, "/data/local/tmp/cv-scrcpy.bin:/data/local/tmp/evil.jar")
        server(302, "/data/local/tmp/sub/cv-scrcpy-x.bin")
        server(303, "$appDir/../files/scrcpy-3.3.4-server.jar")
        server(304, "$appDir/sub/scrcpy-3.3.4-server.jar")
        assertEquals(emptyList<Int>(), run(listOf(301, 302, 303, 304)))
    }

    @Test
    fun a_name_that_starts_right_but_climbs_into_a_folder_is_not_ended() {
        // The glob alone would match these (prefix, anything, suffix); only the "no slash in the file name" check refuses them.
        server(401, "/data/local/tmp/cv-scrcpy-dir/evil.bin")
        server(402, "$appDir/scrcpy-a/b-server.jar")
        assertEquals(emptyList<Int>(), run(listOf(401, 402)))
    }

    @Test
    fun nothing_found_ends_nothing_and_the_command_still_finishes() {
        assertEquals(emptyList<Int>(), run(emptyList()))
    }

    @Test
    fun a_folder_that_cannot_be_quoted_gives_no_command_at_all() {
        assertNull(OwnScrcpyKill.command("/a'b"))
        assertNull(OwnScrcpyKill.command("relative/dir"))
        assertNull(OwnScrcpyKill.command("/a\nb"))
    }

    @Test
    fun the_command_never_kills_by_name() {
        val command = OwnScrcpyKill.command(appDir)!!
        assertFalse(command, command.contains("pkill"))
        assertTrue(command, command.contains("environ"))
    }
}
