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

    /**
     * Every way a setting can be put that the app uses or could use: `Settings.Global.putX(`, an imported `Global.putX(`, a
     * method reference `Settings.Global::putInt`, a `settings put global` shell command with any spacing, the argument-array form,
     * the recorder's put helper, and a ContentResolver insert/update/call on the Settings.Global URIs (checked per file below).
     */
    private val putPatterns = listOf(
        Regex("""Settings\s*\.\s*(Global|Secure|System)\s*(\.|::)\s*put\w*"""),
        Regex("""\bGlobal\s*(\.|::)\s*put\w*"""),
        Regex("""settings\s+put\s+global"""),
        Regex(""""put"\s*,\s*"global""""),
        Regex("""putGlobalSetting\s*\("""),
        Regex("""allowWirelessDebugging"""),
    )
    private val aliasImport = Regex("""import\s+android\.provider\.Settings(\.\w+)?\s+as\s+\w+""")
    private val resolverWrite = Regex("""\.\s*(insert|update|call)\s*\(""")
    private val settingsUri = Regex("""Settings\s*\.\s*(Global|Secure)\s*\.\s*(CONTENT_URI|getUriFor)""")

    private fun relative(file: File) = file.relativeTo(root).path.replace(File.separatorChar, '/')

    private fun sources() = root.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }

    private fun codeLines(file: File) = file.readLines().withIndex()
        .filterNot { (_, line) -> line.trim().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") } }

    @Test
    fun `no file outside the guarded writers puts a global setting`() {
        val offenders = sources().filter { relative(it) !in guardedWriters }.flatMap { file ->
            val lines = codeLines(file).toList()
            val direct = lines.filter { (_, line) -> putPatterns.any { it.containsMatchIn(line) } }
            val aliased = lines.filter { (_, line) -> aliasImport.containsMatchIn(line) }
            // A ContentResolver write on a Settings URI: the file both names the Settings URI and calls insert/update/call.
            val resolver = if (lines.any { (_, l) -> settingsUri.containsMatchIn(l) } && lines.any { (_, l) -> resolverWrite.containsMatchIn(l) })
                lines.filter { (_, l) -> resolverWrite.containsMatchIn(l) } else emptyList()
            (direct + aliased + resolver).map { (i, line) -> "${relative(file)}:${i + 1}: ${line.trim()}" }
        }.toList()
        assertTrue("an unguarded settings put (a write of adb_enabled / adb_wifi_enabled must read first; route it through AdbSettingsWriter.write):\n" + offenders.joinToString("\n"), offenders.isEmpty())
    }

    @Test
    fun `the guard scan itself catches each way of writing`() {
        val samples = listOf(
            "Settings.Global.putInt(cr, k, 1)", "  Settings . Global . putString(cr, k, v)", "Global.putInt(cr, k, 1)",
            "val f = Settings.Global::putInt", "run(\"settings  put  global adb_enabled 1\")", "arrayOf(\"settings\", \"put\", \"global\", k, v)".replace("\"settings\", ", ""),
            "putGlobalSetting(k, v)", "method.name == \"allowWirelessDebugging\"",
        )
        samples.forEach { line -> assertTrue("not caught: $line", putPatterns.any { it.containsMatchIn(line) }) }
        assertTrue(aliasImport.containsMatchIn("import android.provider.Settings.Global as G"))
        assertTrue(aliasImport.containsMatchIn("import android.provider.Settings as S"))
    }

    @Test
    fun `the approval reads before it calls allowWirelessDebugging`() {
        val approval = File(root, "server/WirelessDebuggingApproval.kt").readText()
        val fn = approval.substring(approval.indexOf("fun approveCurrentNetwork"))
        val read = fn.indexOf("getGlobalSetting(WD_SETTING, READ_TIMEOUT_MS) == \"1\"")
        val call = fn.indexOf("approveIdentity(identity, alwaysAllow)")
        assertTrue("the read must come first", read in 0 until call)
        // allowWirelessDebugging is reached only through approveIdentity.
        val others = sources().filter { relative(it) != "server/WirelessDebuggingApproval.kt" && codeLines(it).any { (_, l) -> l.contains("allowWirelessDebugging") } }.map { relative(it) }.toList()
        assertTrue("allowWirelessDebugging is called only by WirelessDebuggingApproval: $others", others.isEmpty())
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
        assertTrue("the writer keeps its own put guarded by the router", writer.contains("AdbSettingsWriteRouter.write("))
        assertTrue("the Shizuku-mode off write names its read", approval.contains("already reads 0: nothing written"))
    }

    @Test
    fun `no other call site reaches the recorder's put`() {
        val offenders = sources()
            .filter { relative(it) !in guardedWriters && it.readText().contains("setDebuggingSetting(") }
            .map { relative(it) }
            .filter { it != "server/RecorderServiceImpl.kt" }.toList()
        assertTrue("setDebuggingSetting is called only by AdbSettingsWriter: $offenders", offenders.isEmpty())
    }
}
