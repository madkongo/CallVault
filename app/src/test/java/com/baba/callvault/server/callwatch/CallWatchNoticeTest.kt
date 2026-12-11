/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server.callwatch

import com.baba.callvault.server.callwatch.CallWatchNotice.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Design §5.8 (r4 M5) notice rows, the `call_watch` v1 dump and the armed policy's wire form; §5.1 allow-list. */
class CallWatchNoticeTest {
    private fun snap(cell: CellRead, vararg calls: Pair<String, CallWatch.Outcome>) = CallWatch.Snapshot(
        armed = true, spares = 2, procVisible = true, uidObserver = true, cell = cell,
        records = calls.map { CallWatch.CallRecord(100L, it.first, it.second, it.first, 1) }, skips = emptyMap(), open = false,
    )

    private fun read(cell: CellRead, vararg calls: Pair<String, CallWatch.Outcome>, watch: String = "LIVE") =
        CallWatchDump.parse(CallWatchDump.encode(watch, 5L, "default:cb,sub1:cb", 5, "held", snap(cell, *calls)))

    private val record = CellRead(WatchCell.RECORD, "measured")

    @Test fun `dump round-trips and never carries the policy`() {
        val text = CallWatchDump.encode("LIVE", 5L, "default:cb", 5, "held", snap(record, "RECORD" to CallWatch.Outcome.RECORDED))
        val r = CallWatchDump.parse(text)!!
        assertEquals(1, r.calls.size); assertEquals(CallWatch.Outcome.RECORDED, r.calls[0].outcome)
        assertTrue(!text.contains("rule_in") && !text.contains("codec"))
    }

    @Test fun `a higher version, an unknown cell or a missing field reads as unreadable`() {
        assertNull(CallWatchDump.parse("v=2;watch=LIVE"))
        assertNull(CallWatchDump.parse("v=1;watch=LIVE"))
        assertNull(CallWatchDump.parse(null))
        assertEquals(State.NOT_COVERED, CallWatchNotice.decide(null, 0, 1_000, 0, false).state)
    }

    @Test fun `M5 - a COUNT_ONLY cell with no calls is NOT_COVERED, never COVERED`() {
        val v = CallWatchNotice.decide(read(CellRead(WatchCell.COUNT_ONLY, "gate_shizuku")), 0, 1_000, 0, false)
        assertEquals(State.NOT_COVERED, v.state)
    }

    @Test fun `M5 - RECORD cell with one per-call COUNT_ONLY is PARTIAL`() {
        val v = CallWatchNotice.decide(read(record, "APK_MOVED" to CallWatch.Outcome.COUNT_CALL), 0, 1_000, 1, false)
        assertEquals(State.PARTIAL, v.state); assertEquals(listOf("APK_MOVED"), v.reasons)
    }

    @Test fun `M5 - RECORD cell with one LATCH_BUSY is NOT_COVERED`() {
        val v = CallWatchNotice.decide(read(record, "LATCH_BUSY" to CallWatch.Outcome.MISSED), 0, 1_000, 1, false)
        assertEquals(State.NOT_COVERED, v.state)
    }

    @Test fun `all recorded with a readable call log and VoIP off is COVERED, VoIP on is PARTIAL`() {
        assertEquals(State.COVERED, CallWatchNotice.decide(read(record, "RECORD" to CallWatch.Outcome.RECORDED), 0, 1_000, 1, false).state)
        assertEquals(State.PARTIAL, CallWatchNotice.decide(read(record, "RECORD" to CallWatch.Outcome.RECORDED), 0, 1_000, 1, true).state)
    }

    @Test fun `no call history is never COVERED, and a call-log row nobody matched is missed`() {
        assertEquals(State.NOT_COVERED, CallWatchNotice.decide(read(record), 0, 1_000, null, false).state)
        assertEquals(State.NOT_COVERED, CallWatchNotice.decide(read(record), 0, 1_000, 1, false).state)
    }

    @Test fun `a watch that is not LIVE is NOT_COVERED`() {
        assertEquals(State.NOT_COVERED, CallWatchNotice.decide(read(record, watch = "OFF(lock)"), 0, 1_000, 0, false).state)
    }

    @Test fun `the policy round-trips and an unknown version or a bad field never arms`() {
        val p = CallWatchPolicy(true, false, true, true, true, false, "voice_call", "aac", 64_000, true)
        assertEquals(p, CallWatchPolicy.parse(p.encode()))
        assertNull(CallWatchPolicy.parse(p.encode().replace("v=1", "v=2")))
        assertNull(CallWatchPolicy.parse(p.encode().replace("source=voice_call", "source=a;b")))
        assertNull(CallWatchPolicy.parse(""))
    }

    @Test fun `allow-list - standalone 13 to 17 RECORD, 12 RECORD via scrcpy, 11 COUNT_ONLY, Shizuku and root COUNT_ONLY, below 30 not covered`() {
        (33..37).forEach { assertEquals(WatchCell.RECORD, CallWatchSupport.cell(WatchHostMode.STANDALONE, it).cell) }
        listOf(31, 32).forEach { assertTrue(CallWatchSupport.cell(WatchHostMode.STANDALONE, it).needsScrcpy) }
        assertEquals(WatchCell.COUNT_ONLY, CallWatchSupport.cell(WatchHostMode.STANDALONE, 30).cell)
        (30..37).forEach {
            assertEquals(WatchCell.COUNT_ONLY, CallWatchSupport.cell(WatchHostMode.SHIZUKU, it).cell)
            assertEquals(WatchCell.COUNT_ONLY, CallWatchSupport.cell(WatchHostMode.ROOT, it).cell)
        }
        assertEquals(WatchCell.NOT_COVERED, CallWatchSupport.cell(WatchHostMode.STANDALONE, 29).cell)
        assertEquals(WatchCell.NOT_COVERED, CallWatchSupport.cell(null, 34).cell)
    }
}
