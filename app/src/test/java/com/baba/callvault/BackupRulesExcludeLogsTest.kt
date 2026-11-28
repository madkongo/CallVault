/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-A1, security L8 (design §2.1, §9): the always-on files hold every call's decisions and the transport history; none may
 * leave the phone. Neither rules file may include an always-on file by name, nor the file domain other than `transfer/`, and no
 * always-on file is written under `transfer/` (each sink names its file at the top of `filesDir`).
 */
class BackupRulesExcludeLogsTest {

    /** Every always-on file and the source file that names it. */
    private val alwaysOn = mapOf(
        "usb_debugging_events.txt" to "integrations/adb/UsbDebuggingEvents.kt",
        "call_decisions.txt" to "system/diagnostics/CallDecisionJournal.kt",
        "setup-journal.log" to "utils/SetupJournal.kt",
        "crash_journal.txt" to "system/diagnostics/CrashJournal.kt",
        "drive_copy_journal.txt" to "system/storage/DriveCopyJournal.kt",
        "drive_copy_journal_copier.txt" to "system/storage/DriveCopyJournal.kt",
    )

    private fun xml(name: String): String =
        File("src/main/res/xml/$name").readText().replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")

    /** What [rules] would let leave the phone that it must not; empty when nothing. */
    private fun leaks(rules: String): List<String> {
        val includes = Regex("""<include\s+domain="(\w+)"\s+path="([^"]*)"\s*/>""").findAll(rules).map { it.groupValues[1] to it.groupValues[2] }.toList()
        return includes.flatMap { (domain, path) ->
            listOfNotNull(
                "$domain:$path names an always-on file".takeIf { alwaysOn.keys.any { path.contains(it) } },
                "$domain:$path includes the file domain beyond transfer/".takeIf { domain == "file" && path != "transfer/" },
                "$domain:$path includes a whole domain".takeIf { path == "." || path.isEmpty() },
            )
        }
    }

    @Test
    fun `neither rules file lets an always-on file leave the phone`() {
        assertEquals(emptyList<String>(), leaks(xml("data_extraction_rules.xml")))
        assertEquals(emptyList<String>(), leaks(xml("backup_rules.xml")))
    }

    @Test
    fun `the check trips on each way a rule could include them`() {
        assertTrue(leaks("""<include domain="file" path="call_decisions.txt" />""").isNotEmpty())
        assertTrue(leaks("""<include domain="file" path="." />""").isNotEmpty())
        assertTrue(leaks("""<include domain="root" path="files/usb_debugging_events.txt" />""").isNotEmpty())
        assertTrue(leaks("""<include domain="file" path="transfer/" />""").isEmpty())
    }

    @Test
    fun `every always-on file is written at the top of filesDir, never under transfer`() {
        val root = File("src/main/java/com/baba/callvault")
        alwaysOn.forEach { (name, source) ->
            val text = File(root, source).readText()
            assertTrue("$source names $name", text.contains("\"$name\""))
            assertTrue("$name is not under transfer/", !text.contains("transfer/$name") && !name.contains('/'))
            // The two files of the always-on writer are opened by AlwaysOnFile, at File(context.filesDir, fileName).
            val writer = if (text.contains("AlwaysOnFile(")) File(root, "system/diagnostics/AlwaysOnFile.kt").readText() else text
            assertTrue("$source writes into filesDir", writer.contains("File(context.filesDir, "))
        }
    }
}
