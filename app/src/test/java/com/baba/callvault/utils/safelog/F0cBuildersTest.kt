/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.FailureReason
import com.baba.callvault.integrations.adb.TraceText
import com.baba.callvault.services.call.ForegroundStartGuard
import com.baba.callvault.services.recording.OtherRecorders
import com.baba.callvault.services.recording.verdict.CallFacts
import com.baba.callvault.services.recording.verdict.CallVerdict
import com.baba.callvault.services.recording.verdict.CapturePath
import com.baba.callvault.services.recording.verdict.Connection
import com.baba.callvault.services.recording.verdict.EndMicRead
import com.baba.callvault.services.recording.verdict.FinishState
import com.baba.callvault.services.recording.verdict.TakenReading
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.health.MicPrivacy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * BabApps #484 F0c (design W3-G12B2 §1.3, §10): the shared String builders now return a [SafeLine]. Each is checked three ways:
 * its type (read through `Any`, so the check compiles against either form), its golden bytes (the same text the String form
 * wrote, for every value that was safe), and a leak sample that must not appear. [SafeLine.toString] is its render, so a
 * String template that has not moved yet reads the same text.
 */
class F0cBuildersTest {

    private val person = "20261110_101010.000+0200_in_Dana Cohen.ogg"
    private val leaky = IOException("write failed: ENOSPC at /storage/Dana Cohen/$person to 192.168.1.5")

    private fun isSafeLine(x: Any?) = x is SafeLine

    private fun cleanOf(text: String) {
        listOf("Dana", "Cohen", "192.168", "0501234567").forEach { assertFalse("$text leaks $it", text.contains(it)) }
    }

    @Test
    fun `catalogStart is a SafeLine with the same bytes and no name`() {
        val line: Any = CallEndLog.catalogStart(person, 100L)
        assertTrue(isSafeLine(line))
        assertEquals("catalog write start: stamp=20261110101010000.ogg dir=in size=100", line.toString())
    }

    @Test
    fun `catalogEnd done and failed are SafeLines, and the failure is never its message`() {
        val done: Any = CallEndLog.catalogEnd(person, 10L, 12L, null)
        assertTrue(isSafeLine(done))
        assertEquals("catalog write done: stamp=20261110101010000.ogg dir=in size=10 elapsed=12ms", done.toString())
        val failed: Any = CallEndLog.catalogEnd(person, 10L, 12L, leaky)
        assertTrue(isSafeLine(failed))
        assertTrue(failed.toString(), failed.toString().startsWith("catalog write FAILED: stamp=20261110101010000.ogg dir=in size=10 elapsed=12ms IOException (errno 28 ENOSPC)"))
        cleanOf(failed.toString())
    }

    @Test
    fun `slowRowProbe is a SafeLine only above the limit`() {
        assertEquals(null, CallEndLog.slowRowProbe(person, 1L, CallEndLog.SLOW_ROW_PROBE_MS, 0L))
        val slow: Any = CallEndLog.slowRowProbe(person, 5L, CallEndLog.SLOW_ROW_PROBE_MS + 1, 0L)!!
        assertTrue(isSafeLine(slow))
        assertEquals("slow list duration probe: stamp=20261110101010000.ogg dir=in length=5 elapsed=2001ms result=0ms", slow.toString())
    }

    @Test
    fun `failureCause is a SafeLine and carries the class and place, not the message or the address`() {
        val cause: Any = TraceText.failureCause(leaky)
        assertTrue(isSafeLine(cause))
        assertTrue(cause.toString(), cause.toString().startsWith("IOException (errno 28 ENOSPC)"))
        cleanOf(cause.toString())
        assertEquals("returned false (no exception)", TraceText.failureCause(null).toString())
        assertTrue(isSafeLine(TraceText.failureCause(null)))
    }

    @Test
    fun `readBack is a SafeLine with the same bytes`() {
        assertTrue(isSafeLine(TraceText.readBack(0)))
        assertEquals("adb_wifi_enabled read-back=0", TraceText.readBack(0).toString())
        assertEquals("adb_wifi_enabled read-back=1", TraceText.readBack(1).toString())
        assertEquals("adb_wifi_enabled read-back=unreadable", TraceText.readBack(null).toString())
    }

    @Test
    fun `EndMicRead describe is a SafeLine with the same bytes`() {
        val taken = TakenReading(MicPrivacy.State.BLOCKED, 5_000L)
        assertTrue(isSafeLine(EndMicRead.describe(taken, endedAtElapsedMs = 0L)))
        assertEquals("mic_read=dropped(age_ms=5000)", EndMicRead.describe(taken, endedAtElapsedMs = 0L).toString())
        assertEquals("mic_read=ok(age_ms=800)", EndMicRead.describe(TakenReading(MicPrivacy.State.ALLOWED, 800L), endedAtElapsedMs = 0L).toString())
        assertEquals("mic_read=none", EndMicRead.describe(null, endedAtElapsedMs = 0L).toString())
        assertEquals("mic_read=unreadable", EndMicRead.describe(TakenReading(null, 100L), endedAtElapsedMs = 0L).toString())
    }

    @Test
    fun `OtherRecorders describe is a SafeLine and never names an unknown app`() {
        assertTrue(isSafeLine(OtherRecorders.describe(OtherRecorders.Outcome.Busy)))
        assertEquals("not read: an earlier read was still running", OtherRecorders.describe(OtherRecorders.Outcome.Busy).toString())
        assertEquals("not read: the recorder did not answer in time", OtherRecorders.describe(OtherRecorders.Outcome.TimedOut).toString())
        assertEquals("none", OtherRecorders.describe(OtherRecorders.Outcome.Read(emptyList())).toString())
        val read = OtherRecorders.describe(OtherRecorders.Outcome.Read(listOf("com.bank.app", "org.dana.cohen.notes"))).toString()
        assertTrue(read, read.startsWith("[") && read.endsWith("]"))
        assertFalse(read, read.contains("bank") || read.contains("dana") || read.contains("cohen"))
    }

    @Test
    fun `CallVerdict evidence is a SafeLine with the same fields`() {
        val facts = CallFacts(path = CapturePath.DIRECT, finish = FinishState.FINALISED, sizeBytes = 500_000L, connection = Connection.Yes(0L), nearChannel = 0, nearSource = "app")
        val line: Any = CallVerdict.evidence(facts, CallOutcome.Failed(FailureReason.PART_SILENT, "read faults"))
        assertTrue(isSafeLine(line))
        val text = line.toString()
        assertTrue(text, text.startsWith("verdict=FAILED PART_SILENT (read faults) path=DIRECT finish=FINALISED connected=yes offset=0ms offset_source=none near_ch=0 near_src=app "))
        assertTrue(text, text.contains("measured_ms=-1 sides=not measured dead_ch=none zero_from_first_window=false tail_ms=0 tail_covered_ms=0 mute_spans=0 hold_spans=0 hold_unreadable_spans=0 mic_access=not off mic_reads=0 read_fault_ms=0 dropped_tail_ms=0"))
    }

    @Test
    fun `ForegroundStartGuard describe is a SafeLine and never the exception message`() {
        val line: Any = ForegroundStartGuard.describe("START_RECORDING", IllegalStateException("not allowed for Dana Cohen"), batteryExempt = false)
        assertTrue(isSafeLine(line))
        assertTrue(line.toString(), line.toString().startsWith("service start refused for "))
        assertTrue(line.toString(), line.toString().contains("IllegalStateException") && line.toString().endsWith("batteryExempt=false"))
        cleanOf(line.toString())
        assertFalse(line.toString(), line.toString().contains("not allowed"))
    }
}
