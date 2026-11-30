package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** W3-G13 §4.2 (N2-045): which `com.genymobile.scrcpy.Server` is ours, by its own CLASSPATH and nothing else. */
class OwnScrcpyServerTest {

    private val app = "com.baba.callvault"
    private fun ours(cp: String?) = OwnScrcpyServer.isOurs(cp, app)

    @Test
    fun our_jars_in_our_folders_are_ours() {
        assertTrue(ours("/data/local/tmp/cv-scrcpy-3.3.4-0123456789ab.bin"))
        assertTrue(ours("/data/local/tmp/cv-scrcpy.bin")) // the name before the version and hash were in it
        assertTrue(ours("/data/local/cv-scrcpy/cv-scrcpy-3.3.4-0123456789ab.bin"))
        assertTrue(ours("/storage/emulated/0/Android/data/com.baba.callvault/files/scrcpy-3.3.4-server.jar"))
    }

    @Test
    fun a_desktop_style_scrcpy_is_not_ours() {
        assertFalse(ours("/data/local/tmp/scrcpy-server.jar"))
        assertFalse(ours("/data/local/tmp/scrcpy-server-v3.3.4"))
        assertFalse(ours("/sdcard/scrcpy-server.jar"))
        assertFalse(ours("/data/local/tmp/cv-scrcpy.jar"))
    }

    @Test
    fun another_apps_folder_and_nested_or_traversing_paths_are_not_ours() {
        assertFalse(ours("/storage/emulated/0/Android/data/com.example.other/files/scrcpy-3.3.4-server.jar"))
        assertFalse(ours("/storage/emulated/0/Android/data/com.baba.callvault.instrtest/files/scrcpy-3.3.4-server.jar"))
        assertFalse(ours("/data/local/tmp/sub/cv-scrcpy-x.bin"))
        assertFalse(ours("/data/local/tmp/../tmp/cv-scrcpy-x.bin"))
        assertFalse(ours("/data/local/cv-scrcpy/../x/cv-scrcpy-x.bin"))
    }

    @Test
    fun a_list_of_entries_or_no_classpath_is_not_ours() {
        assertFalse(ours("/data/local/tmp/cv-scrcpy.bin:/data/local/tmp/evil.jar"))
        // The app-folder rule reads only the last directory, so these two are caught by the entry-list and `..` checks alone.
        assertFalse(ours("/data/local/tmp/evil.jar:/storage/emulated/0/Android/data/com.baba.callvault/files/scrcpy-3.3.4-server.jar"))
        assertFalse(ours("/storage/emulated/0/Android/data/com.baba.callvault/files/../files/scrcpy-3.3.4-server.jar"))
        assertFalse(ours(null))
        assertFalse(ours(""))
        assertFalse(ours("   "))
    }

    @Test
    fun the_classpath_is_read_out_of_a_nul_separated_environment() {
        val env = "PATH=/system/bin\u0000CLASSPATH=/data/local/tmp/cv-scrcpy.bin\u0000ANDROID_DATA=/data\u0000"
        assertEquals("/data/local/tmp/cv-scrcpy.bin", OwnScrcpyServer.classpathOf(env))
        assertNull(OwnScrcpyServer.classpathOf("PATH=/system/bin\u0000"))
        assertNull(OwnScrcpyServer.classpathOf(""))
    }
}
