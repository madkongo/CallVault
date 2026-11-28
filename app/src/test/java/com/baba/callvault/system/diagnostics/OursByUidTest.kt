/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import com.baba.callvault.utils.Redaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B (design W3-G12 §3.9, security R2-9, R3-6, review R3-M3): a logcat line is ours by our uid, or by our `CV:` tag AND
 * the recorder's uid (2000 or 0); never by pid alone. With no uid column, ours only with the tag AND a pid of ours in the
 * same dump's `ps`.
 */
class OursByUidTest {

    private val appUid = 10234
    private val ps = """
        USER           PID ARGS
        u0_a234       4242 com.baba.callvault
        u0_a234       4300 com.baba.callvault:drive
        shell         5000 app_process / com.baba.callvault.server.RecorderServer --x
        shell         5100 app_process / com.genymobile.scrcpy.Server 2.0
        u0_a99        6000 com.whatsapp
    """.trimIndent()

    @Test
    fun uidNamesAndNumbersParse() {
        assertEquals(0, LogUid.parse("root"))
        assertEquals(2000, LogUid.parse("shell"))
        assertEquals(1000, LogUid.parse("system"))
        assertEquals(10123, LogUid.parse("u0_a123"))
        assertEquals(1_010_123, LogUid.parse("u10_a123"))
        assertEquals(90_007, LogUid.parse("u0_i7"))
        assertEquals(10234, LogUid.parse("10234"))
        // Round 2 (review L5): logcat's short AID names are numbers too, so the header does not fall back for them.
        assertEquals(1001, LogUid.parse("radio"))
        assertEquals(1013, LogUid.parse("media"))
        assertNull(LogUid.parse("vendor_x"))
        assertEquals(LogUid.Column.Symbolic("vendor_x"), LogUid.column("vendor_x"))
        assertEquals(LogUid.Column.Absent, LogUid.column(null))
    }

    @Test
    fun withTheUidColumnOursIsOurUidOrOurTagFromTheRecordersUid() {
        val none = emptySet<Int>()
        assertTrue(LogUid.isOurs("CV:Recorder", 5000, LogUid.Column.Uid(2000), appUid, none).first)
        assertTrue(LogUid.isOurs("CV:Recorder", 5000, LogUid.Column.Uid(0), appUid, none).first)
        assertTrue(LogUid.isOurs("AudioRecord", 4242, LogUid.Column.Uid(appUid), appUid, none).first)
        // A CV: tag from another uid is not ours, and neither is a shell line without our tag.
        assertFalse(LogUid.isOurs("CV:Recorder", 6000, LogUid.Column.Uid(10099), appUid, none).first)
        assertFalse(LogUid.isOurs("adbd", 5000, LogUid.Column.Uid(2000), appUid, none).first)
        assertEquals(LogUid.By.UID, LogUid.isOurs("CV:Recorder", 5000, LogUid.Column.Uid(2000), appUid, none).second)
    }

    @Test
    fun withoutTheColumnOursNeedsOurTagAndAPidOfOursInTheSamePs() {
        val pids = LogUid.ourPids(ps, "com.baba.callvault")
        assertEquals(setOf(4242, 4300, 5000), pids)
        assertTrue(LogUid.isOurs("CV:Recorder", 5000, LogUid.Column.Absent, appUid, pids).first)
        assertTrue(LogUid.isOurs("CV:Drive", 4300, LogUid.Column.Symbolic("vendor_x"), appUid, pids).first)
        // A reused pid of another app writing a non-CV tag is not ours; nor is a CV: tag from a pid not ours.
        assertFalse(LogUid.isOurs("WhatsApp", 4242, LogUid.Column.Absent, appUid, pids).first)
        assertFalse(LogUid.isOurs("CV:Recorder", 6000, LogUid.Column.Absent, appUid, pids).first)
        assertEquals(LogUid.By.TAG_AND_PROCESS, LogUid.isOurs("CV:Recorder", 5000, LogUid.Column.Absent, appUid, pids).second)
    }

    @Test
    fun theHeaderParserReadsTheUidColumnWhenThereIsOne() {
        val withUid = "11-28 10:00:00.000  shell  5000  5001 I CV:Recorder: started"
        val numeric = "11-28 10:00:00.000  10234  4242  4250 W AudioRecord: start"
        val without = "11-28 10:00:00.000  4242  4250 I CV:Main: hello"
        assertEquals(LogUid.Column.Uid(2000), SystemLogFilter.uidColumnOf(withUid))
        assertEquals(LogUid.Column.Uid(10234), SystemLogFilter.uidColumnOf(numeric))
        assertEquals(LogUid.Column.Absent, SystemLogFilter.uidColumnOf(without))
        assertEquals("CV:Recorder", SystemLogFilter.tagOf(withUid))
        assertEquals(5000 to SystemLogFilter.logClockMillis(withUid)!!, SystemLogFilter.pidAndTime(withUid))
        assertEquals(4242 to SystemLogFilter.logClockMillis(numeric)!!, SystemLogFilter.pidAndTime(numeric))
        assertEquals(4242 to SystemLogFilter.logClockMillis(without)!!, SystemLogFilter.pidAndTime(without))
        // The test hook for device run B3: the column stripped, the line reads as one with no uid.
        assertEquals(without.replace("4242  4250 I CV:Main", "4242  4250 I CV:Main"), SystemLogFilter.stripUidColumn(without))
        assertEquals("11-28 10:00:00.000  5000  5001 I CV:Recorder: started", SystemLogFilter.stripUidColumn(withUid))
    }

    @Test
    fun theRedactorKeepsAHeaderWithAUidColumnWhole() {
        // Without the header protection the ids read as a phone number ("10234 4242 4250").
        for (line in listOf(
            "11-28 10:00:00.000  10234  4242  4250 I AudioRecord: start",
            "11-28 10:00:00.000  u0_a234  4242  4250 I AudioRecord: start",
            "11-28 10:00:00.000  4242  4250 I AudioRecord: start",
        )) assertEquals(line, Redaction.clean(line, Redaction.Target.EXPORT, "0123456789abcdef"))
    }

    @Test
    fun theOursByLineSaysWhichRuleApplied() {
        val pids = LogUid.ourPids(ps, "com.baba.callvault")
        val withUid = listOf("11-28 10:00:00.000  shell  5000  5001 I CV:Recorder: started", "11-28 10:00:00.000  1000  900  901 I ActivityManager: x")
        assertEquals("ours by: each line's uid (a number, or a short system name such as radio read as its uid); 1 of 2 lines are CallVault's", SystemLogCollector.oursBy(withUid, appUid, pids))
        val without = withUid.map(SystemLogFilter::stripUidColumn)
        assertEquals("ours by: tag+process (the log has no uid column); 1 of 2 lines are CallVault's", SystemLogCollector.oursBy(without, appUid, pids))
    }
}
