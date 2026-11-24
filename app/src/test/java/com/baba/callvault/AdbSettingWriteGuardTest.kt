/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * BabApps #411 (field KB G11): on Samsung, writing `adb_enabled=1` while it is already 1 restarts adbd and kills our recorder.
 * Every write of `adb_enabled` / `adb_wifi_enabled` goes through the read-before-write guard of AdbSettingsWriteRouter (the app
 * side) and DebuggingSettingWrite (the recorder side). This scan fails the build when another file writes one of those keys:
 * a direct `Settings.Global.put*`, a `settings put global`, or a `putGlobalSetting` call outside the guarded writers.
 */
class AdbSettingWriteGuardTest {

    private val root: File = listOf(File("src/main/java/com/baba/callvault"), File("app/src/main/java/com/baba/callvault"))
        .first { it.isDirectory }

    /** The only files that may put these settings; each reads before it writes. */
    private val guardedWriters = setOf(
        "integrations/adb/AdbSettingsWriter.kt",   // the app's own put (after the router's guard) and its shell command (guarded in the shell)
        "server/DebuggingSettingWrite.kt",         // the recorder's put (guarded by `current`)
        "server/WirelessDebuggingApproval.kt",     // putGlobalSetting (only called by DebuggingSettingWrite) and the guarded off write
    )

    private val putPattern = Regex("""Settings\.(Global|Secure|System)\.put\w*\(|settings put global|"put",\s*"global"|putGlobalSetting\(""")

    private fun relative(file: File) = file.relativeTo(root).path.replace(File.separatorChar, '/')

    @Test
    fun `no file outside the guarded writers puts a global setting`() {
        val offenders = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { relative(it) !in guardedWriters }
            .flatMap { file ->
                // Any settings put outside the guarded writers (the key may sit in a constant on another line, so the key is not matched).
                file.readLines().withIndex()
                    .filterNot { (_, line) -> line.trim().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") } }
                    .filter { (_, line) -> putPattern.containsMatchIn(line) }
                    .map { (i, line) -> "${relative(file)}:${i + 1}: ${line.trim()}" }
            }.toList()
        assertTrue("an unguarded settings put (a write of adb_enabled / adb_wifi_enabled must read first; route it through AdbSettingsWriter.write):\n" + offenders.joinToString("\n"), offenders.isEmpty())
    }

    @Test
    fun `the guarded writers still read before they write`() {
        val router = File(root, "integrations/adb/AdbSettingsWriteRouter.kt").readText()
        val recorder = File(root, "server/DebuggingSettingWrite.kt").readText()
        val approval = File(root, "server/WirelessDebuggingApproval.kt").readText()
        val writer = File(root, "integrations/adb/AdbSettingsWriter.kt").readText()
        assertTrue("the router must check the value before every route", router.contains("alreadyAtValue(key, value, routes)"))
        assertTrue("the recorder must check the value before its put", recorder.contains("current(key"))
        assertTrue("the Shizuku-mode off write must read first", approval.contains("getGlobalSetting(WD_SETTING) == \"0\""))
        assertTrue("the shell command must read before it puts", writer.contains("settings get global"))
    }

    @Test
    fun `no other call site reaches the recorder's put`() {
        val offenders = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { relative(it) !in guardedWriters && it.readText().contains("setDebuggingSetting(") }
            .map { relative(it) }
            .filter { it != "server/RecorderServiceImpl.kt" }.toList()
        assertTrue("setDebuggingSetting is called only by AdbSettingsWriter: $offenders", offenders.isEmpty())
    }
}
