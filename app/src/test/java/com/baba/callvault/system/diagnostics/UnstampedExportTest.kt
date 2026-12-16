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
import com.baba.callvault.utils.JournalExport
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
    fun journalKeepsOnlyExactNestedThrowableHeads() {
        val stamp = "2026-01-01 13:21:13.123"
        val entry = listOf(
            "$stamp IOException: CanaryOuter",
            "Caused by: CanaryBetween Exception: CanaryNested",
            "\tSuppressed: Canary words java.io.IOException: CanaryNested",
            "  Caused by:  IOException: CanarySpace",
            "Suppressed: \tException: CanaryTab",
            "Caused by: Canary: IOException: CanaryLater",
            "Caused by: Canary..IOException: CanaryEmpty",
            "Suppressed: Canary-IOException: CanaryDash",
            "\tCaused by: java.lang.IllegalStateException: CanaryCause",
            "  Suppressed: IOException: CanarySuppressed",
            "Caused by: Exception: CanarySimple",
            "\tat java.lang.Thread.run(Thread.java:42)",
            "$stamp clean IOException (errno 28 ENOSPC)",
        ).joinToString("\n")
        val lines = JournalExport.clean(entry).lines()
        assertFalse("nested prose escaped", lines.any { "Canary" in it })
        assertEquals(listOf("[message]", "\t[message]", "  [message]") + List(4) { "[message]" }, lines.subList(1, 8))
        assertEquals("\tCaused by: java.lang.IllegalStateException: [message]", lines[8])
        assertEquals("  Suppressed: IOException: [message]", lines[9])
        assertEquals("Caused by: Exception: [message]", lines[10])
        assertEquals("\tat java.lang.Thread.run(Thread.java:42)", lines[11])
        assertTrue(lines.last().endsWith("clean IOException (errno 28 ENOSPC)"))
        assertTrue("Caused by: CanaryBetween Exception: CanaryNested" in AppLogger.redact(entry, strict = false))
    }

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
                    appendLine("$time ${prefix}bare$index Exception: CanaryBare$index")
                    appendLine("$time ${prefix}frame$index IOException: CanaryHead$index")
                    appendLine("at CanaryFrame$index")
                    appendLine("CanaryProse$index")
                    appendLine("$time ${prefix}after$index count=5 $typed")
                    appendLine("$time dots$index IOException: CanaryDots$index")
                    appendLine("... CanaryFrame$index")
                    appendLine("CanaryMore$index")
                    appendLine("at CanaryFrame$index Exception: CanaryMessage")
                    appendLine("at a.b.C.read(C.kt:42) CanarySuffix")
                    appendLine("\tat a.b.C.read(C.kt:42)")
                    appendLine("Caused by: java.io.IOException: CanaryCause$index")
                    appendLine("\t... 2 more")
                    appendLine("$time labels$index lastError: retry Error: offline")
                })
            }
            SetupJournal.init(app)
            val report = runBlocking {
                AppLogger.buildShareableReport(app) { BatteryUseCollector.Section(emptyList(), null) }
            }!!.readText()
            assertFalse("raw exception or continuation escaped", "Canary" in report)
            files.indices.forEach { index ->
                assertTrue("source $index", "source$index TransactionTooLargeException: [message]" in report)
                assertTrue("bare$index Exception: [message]" in report)
                assertTrue("frame$index IOException: [message]" in report)
                assertTrue("after$index count=5 IOException (errno 28 ENOSPC)" in report)
                assertTrue("dots$index IOException: [message]" in report)
                assertTrue("labels$index lastError: retry Error: offline" in report)
                assertTrue("next $index", "next$index count=4 IOException (errno 28 ENOSPC)" in report)
            }
            assertTrue("at a.b.C.read(C.kt:42)" in report)
            assertTrue("Caused by: java.io.IOException: [message]" in report)
            assertTrue("... 2 more" in report)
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
    fun probeMessagesStayPrivateInBothLogSlices() {
        val ours = SystemLogFilter.Ours("com.baba.callvault", 10231)
        fun probe(ms: Int, text: String) = "12-16 16:35:26.$ms 10231  5082  5082 I CV:Probe: $text"
        val raw = listOf(
            probe(396, "USB original IOException: CanaryLogRaw"),
            probe(396, "USB CanaryLogTail"),
            probe(396, "USB IOException (errno 28 ENOSPC)"),
            probe(415, "USB bare Exception: CanaryLogBare"),
            probe(435, "USB frame IOException: CanaryLogHead"),
            probe(435, "at CanaryLogFrame"),
            probe(435, "USB CanaryLogProse"),
            probe(456, "USB next IOException (errno 28 ENOSPC)"),
            probe(470, "USB dots IOException: CanaryLogDots"),
            probe(470, "... CanaryLogFrame"),
            probe(470, "USB CanaryLogMore"),
            probe(480, "USB lastError: retry Error: offline"),
        )
        val render = SystemLineRender(LineSkeleton(emptySet(), emptySet()), AppLogger::redactForReport, ours.uid, setOf(5082))
        for (slice in listOf(SystemLogFilter.select(raw, ours), LogcatHealth.debuggingLines(raw, ours))) {
            val lines = render.render(slice, raw).lines
            assertFalse(lines.any { "Canary" in it })
            assertFalse(lines.any { "USB IOException (errno 28 ENOSPC)" in it })
            assertTrue(lines.any { it.endsWith("USB bare Exception: [message]") })
            assertTrue(lines.any { it.endsWith("USB frame IOException: [message]") })
            assertTrue(lines.any { it.endsWith("USB dots IOException: [message]") })
            assertTrue(lines.any { it.endsWith("USB next IOException (errno 28 ENOSPC)") })
            assertTrue(lines.any { it.endsWith("USB lastError: retry Error: offline") })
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
