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
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.diagnostics.battery.BatteryUseCollector
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DecisionLines
import com.baba.callvault.utils.safelog.templates.WriterLines
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G12-A1 (design §2.1, §9 DecisionJournalTest): `CallEndLog.decision` writes both the shared file and `call_decisions.txt`; the
 * decisions file's 256 KB trim runs on `cv-always-on` and keeps whole lines; the report prints it first among the always-on log
 * sections, in event-time order, and says so when it is empty.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DecisionJournalTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val decisions get() = File(app.filesDir, "call_decisions.txt")
    private val shared get() = File(app.filesDir, "usb_debugging_events.txt")

    /** A decision line and a plain record line, both typed (the sinks take no text). */
    private val offer = SafeLine.of(DecisionLines.VOIP_DECISION_OFFER)
    private val other = SafeLine.of(WriterLines.VOCABULARY_INSTALL_REFUSED)

    @Before
    fun setUp() {
        AlwaysOnWriter.resetForTest()
        decisions.delete()
        shared.delete()
        AlwaysOnFile.lastTrimThreadForTest = null
    }

    @After
    fun tearDown() {
        AlwaysOnWriter.resetForTest()
        decisions.delete()
        shared.delete()
    }

    @Test
    fun `a decision reaches both files, a record only the shared one`() {
        CallEndLog.decision(app, offer)
        CallEndLog.record(app, other)
        val journal = CallDecisionJournal.readForReport(app).orEmpty()
        val events = UsbDebuggingEvents.readForReport(app).orEmpty()
        assertTrue(journal, journal.contains(" app call decision: OFFER (auto-start off"))
        assertFalse("no shared-file prefix in the decisions file", journal.contains("call: "))
        assertFalse("only decisions in the decisions file", journal.contains("framework vocabulary install refused"))
        assertTrue(events, events.contains("call: app call decision: OFFER"))
        assertTrue(events, events.contains("call: framework vocabulary install refused"))
    }

    @Test
    fun `both files carry the same event time`() {
        CallEndLog.decision(app, SafeLine.of(DecisionLines.VOIP_OUTCOME_MASTER_SWITCH_OFF, Arg.flag(false), Arg.bytes(0L)))
        val journalStamp = CallDecisionJournal.readForReport(app).orEmpty().take(23)
        val eventStamp = UsbDebuggingEvents.readForReport(app).orEmpty().lines().first { it.contains("NOT STARTED") }.take(23)
        assertEquals(journalStamp, eventStamp)
    }

    @Test
    fun `the 256 KB trim runs on cv-always-on and keeps whole lines`() {
        decisions.writeText((1..3_000).joinToString("") { "2026-11-20 10:00:00.000 phone call decision: old $it ${"y".repeat(80)}\n" })
        val appender = Thread { CallEndLog.decision(app, offer) }.apply { start() }
        appender.join()
        val deadline = System.nanoTime() + 10_000_000_000L
        while (decisions.length() > 256 * 1024 && System.nanoTime() < deadline) Thread.sleep(5)

        assertTrue("trimmed under the cap: ${decisions.length()}", decisions.length() <= 256 * 1024)
        assertEquals(AlwaysOnWriter.THREAD_NAME, AlwaysOnFile.lastTrimThreadForTest)
        val lines = decisions.readLines().filter { it.isNotEmpty() }
        assertTrue(lines.all { Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}(?:@\d+)? (?:phone|app) call decision: """).containsMatchIn(it) })
        assertTrue(lines.last().endsWith("app call decision: OFFER (auto-start off; recorded only if Record is tapped)"))
    }

    @Test
    fun `a failed append is counted and the header says each file's size against its cap`() {
        decisions.mkdirs()   // a directory where the file should be: every append fails
        try {
            val before = AlwaysOnWriter.taskFailureCount
            Thread { CallEndLog.decision(app, offer) }.apply { start() }.join()
            assertEquals(before + 1, AlwaysOnWriter.taskFailureCount)
        } finally {
            decisions.delete()
        }
        shared.writeText("2026-11-20 10:00:03.000 event: x\n")
        val text = report()
        assertTrue(text, Regex("""Always-on files: .*usb_debugging_events\.txt=\d+/262144 bytes""").containsMatchIn(text))
        assertTrue(text, text.contains("call_decisions.txt=0/262144 bytes"))
        assertTrue(text, Regex("""taskFailures=[1-9]""").containsMatchIn(text))
    }

    private fun report(): String = runBlocking {
        AppLogger.buildShareableReport(app) {
            BatteryUseCollector.section(BatteryUseCollector.Fetched(null, "not read in this test"), "com.baba.callvault", 10234, null)
        }
    }!!.readText()

    @Test
    fun `the report prints the decisions first among the always-on log sections, by event time`() {
        // Out of order in the file, as a posted main-thread line and an off-main one can be (review L2).
        decisions.writeText(
            "2026-11-20 10:00:05.000 phone call outcome: later line\n" +
                "2026-11-20 10:00:01.000 phone call decision: earlier line\n",
        )
        shared.writeText("2026-11-20 10:00:03.000 event: a transport line\n2026-11-20 10:00:02.000 event: an older transport line\n")
        val text = report()
        val heading = text.indexOf("--- Call decisions and settings changes (always on) ---")
        assertTrue(text, heading >= 0)
        assertTrue("before the setup journal and the shared file", heading < text.indexOf("--- USB debugging switched off (always on) ---"))
        assertTrue("sorted by event time", text.indexOf("earlier line", heading) < text.indexOf("later line", heading))
        val usb = text.indexOf("--- USB debugging switched off (always on) ---")
        assertTrue("the shared section is sorted too", text.indexOf("an older transport line", usb) < text.indexOf("a transport line", usb))
        assertTrue("the writer's counters are in the header", text.contains("Always-on writer: restarts="))
    }

    @Test
    fun `an empty decisions file is said, not left out`() {
        assertNull(CallDecisionJournal.readForReport(app))
        assertTrue(report().contains("--- Call decisions and settings changes (always on): no lines yet ---"))
    }

    @Test
    fun `entries are ordered by their epoch time, not the local clock string, and a stack trace stays with its entry`() {
        // A DST fall-back: the later event (epoch 2000) carries the earlier local stamp.
        val text = "2026-10-25 02:30:00.000@2000 the later event\n" +
            "2026-10-25 02:50:00.000@1000 the earlier event\n\tat a.B.c(B.kt:1)\n" +
            "2026-10-25 02:40:00.000 an older-format line, placed by its local stamp\n"
        val sorted = AlwaysOnFile.inEventOrder(text)
        assertTrue(sorted, sorted.indexOf("the earlier event") < sorted.indexOf("the later event"))
        assertTrue(sorted, sorted.contains("2026-10-25 02:50:00.000 the earlier event\n\tat a.B.c(B.kt:1)\n"))
        assertFalse("the epoch mark is taken off", sorted.contains("@1000") || sorted.contains("@2000"))
    }

    @Test
    fun `a written line carries its epoch on disk and reads back in the usual form`() {
        Thread { CallEndLog.decision(app, offer) }.apply { start() }.join()
        assertTrue(decisions.readText(), Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}@\d{13} app call decision: OFFER \(auto-start off""").containsMatchIn(decisions.readText()))
        assertTrue(Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3} app call decision: OFFER \(auto-start off""").containsMatchIn(CallDecisionJournal.readForReport(app).orEmpty()))
    }
}
