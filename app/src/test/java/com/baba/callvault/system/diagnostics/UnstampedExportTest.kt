/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.system.diagnostics.battery.BatteryUseCollector
import com.baba.callvault.system.storage.DriveCopyJournal
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.SetupJournal
import com.baba.callvault.utils.safelog.FailureText
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnstampedExportTest {
    @Test
    fun journalMessagesStopAtTheNextEntryInTheSharedReport() {
        val app: Application = ApplicationProvider.getApplicationContext()
        val stamp = "2026-01-01 13:21:13.123"
        val typed = FailureText.describe(IOException("ENOSPC"))
        val marker = "=== a recorder connected; setup finished [journal-end] ==="
        val files = listOf("setup-journal.log", "call_decisions.txt", "usb_debugging_events.txt",
            "drive_copy_journal.txt", "drive_copy_journal_copier.txt")
        try {
            files.forEachIndexed { index, name ->
                val time = if (index == 2) "$stamp@1000" else stamp
                val prefix = if (index == 4) "[:drive] " else "r2 "
                File(app.filesDir, name).writeText(buildString {
                    appendLine("13:21:13.122 CanaryOrphan$index")
                    appendLine("$time ${prefix}source$index TransactionTooLargeException: CanaryRaw$index")
                    appendLine("2026-01-01 13:21:13.12 malformed CanaryTail$index")
                    if (index == 0) appendLine(marker)
                    appendLine("$time next$index count=4 $typed")
                })
            }
            SetupJournal.init(app)
            val report = runBlocking {
                AppLogger.buildShareableReport(app) { BatteryUseCollector.Section(emptyList(), null) }
            }!!.readText()
            assertFalse("raw exception or continuation escaped", "Canary" in report)
            files.indices.forEach { index ->
                assertTrue("source $index", "source$index TransactionTooLargeException: [message]" in report)
                assertTrue("next $index", "next$index count=4 IOException (errno 28 ENOSPC)" in report)
            }
            assertTrue(marker in report)
            assertTrue("[:drive] source4" in report)
            assertTrue("CanaryRaw4" in DriveCopyJournal.readForReport(app).orEmpty())
            assertTrue("CanaryRaw0" in SetupJournal.readForReport().orEmpty())
        } finally {
            SetupJournal.forgetForTest()
            files.forEach { File(app.filesDir, it).delete() }
        }
    }

    @Test
    fun bothLogcatSlicesCutOwnMessagesEvenWhenOnlyTheContinuationMatchesUsb() {
        val ours = SystemLogFilter.Ours("com.baba.callvault", 10311)
        fun line(ms: Int, uid: String, text: String) =
            "01-01 13:21:13.12$ms $uid 1234 1234 I CV:Host: $text"
        val raw = listOf(
            line(1, "shell", "IOException: CanaryRaw"),
            line(1, "shell", "USB CanaryTail"),
            line(2, "u0_a311", "USB JobCancellationException: CanaryApp"),
            line(3, "root", "USB IOException (errno 28 ENOSPC)"),
            line(4, "u0_a312", "USB IOException: CanaryOther"),
        )
        val render = SystemLineRender(LineSkeleton(emptySet(), emptySet()), AppLogger::redactForReport, ours.uid, setOf(1234))
        val selected = SystemLogFilter.select(raw, ours)
        val usb = LogcatHealth.debuggingLines(raw, ours)
        assertFalse(raw.first() in usb)
        for (slice in listOf(selected, usb)) {
            val lines = render.render(slice, raw).lines
            assertFalse(lines.any { "Canary" in it })
            assertTrue(lines.any { "JobCancellationException: [message]" in it })
            assertTrue(lines.any { "USB IOException (errno 28 ENOSPC)" in it })
            assertTrue(lines.any { "shell" in it && it.endsWith("CV:Host: [message]") })
            assertTrue(lines.any { it.endsWith("CV:Host: <word> <word>: <word>") })
        }
        val fallback = SystemLineRender(LineSkeleton(emptySet(), emptySet()), AppLogger::redactForReport, ours.uid, setOf(1234), true)
        assertTrue(fallback.render(raw).lines.first().endsWith("IOException: [message]"))
        assertEquals("[line withheld: not a log line]", render.render(listOf("CanaryFragment")).lines.single())
    }
}
