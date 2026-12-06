/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #522 review round: the settled list (C), ownership and the closed list (D), the evidence, the payload and the no-list gate (F). */
class A11yReviewRoundTest {
    private class Fake(var list: MutableList<Int>) : A11yUidAccess {
        var writes = 0
        override fun readDump(): String? = if (list.isEmpty()) "\tAccessibility UIDs: No UIDs present." else
            "\tAccessibility UIDs: \n" + list.mapIndexed { i, u -> "\t\tUID[$i]=$u" }.joinToString("\n")
        override fun write(uids: List<Int>): Int { writes++; list = uids.toMutableList(); return 0 }
    }

    private class Marker(var set: Boolean = false) : A11yMarker {
        override fun isSet() = set
        override fun set(): Boolean { set = true; return true }
        override fun clear() { set = false }
    }

    private class Queue { val jobs = ArrayList<Pair<Long, Runnable>>(); fun post(d: Long, r: Runnable) { jobs += d to r }; fun step(): Boolean { if (jobs.isEmpty()) return false; jobs.removeAt(0).second.run(); return true } }

    // ---- C: the two-stage rewrite and the app's set ----

    @Test fun `the two-stage rewrite - empty at 30 ms, 10187 at 1 s - ends with 10187 and 2000 on the list`() {
        val f = Fake(mutableListOf(10320)); val q = Queue()
        val h = A11yHold(f, { 0L }, 0L, q::post)
        h.begin(); q.step()                    // the call-start assert: 10320 + 2000
        f.list = mutableListOf()               // AudioService, step one (30 ms): the list is cleared
        h.onAppChange(setOf(10187))
        var wroteBefore = f.writes
        // settle reads: [] then [] (identical), so the write happens on the cleared list
        while (f.writes == wroteBefore && q.step()) Unit
        assertTrue(f.list.contains(2000) && f.list.contains(10187))
        f.list = mutableListOf(10187)          // step two (1 s later): the final list, without ours
        while (q.step()) Unit                  // the re-check 1.5 s after the write
        assertTrue(f.list.toString(), f.list.containsAll(listOf(10187, 2000)))
    }

    @Test fun `the confirmation is forgotten at once, so no blind re-take`() {
        val f = Fake(mutableListOf(10320)); val q = Queue()
        val h = A11yHold(f, { 0L }, 0L, q::post)
        h.begin(); q.step()
        assertTrue(h.confirmOn(A11yWord.BEFORE_RETAKE))
        h.onAppChange(setOf(10320))
        assertFalse(h.confirmOn(A11yWord.BEFORE_RETAKE))
    }

    @Test fun `a uid the app says is no longer enabled is dropped, the others kept, ours added`() {
        val f = Fake(mutableListOf(10320, 10187)); val h = A11yHold(f, { 0L })
        h.begin()
        h.onAppChange(setOf(10320, 10187))
        f.list = mutableListOf(10320, 10187)   // the stale read still shows 10187
        h.onAppChange(setOf(10320))             // the app: 10187 was turned off
        assertEquals(listOf(10320, 2000), f.list)
    }

    @Test fun `with no app set the settled read plus ours is written, other uids kept`() {
        val f = Fake(mutableListOf(10320, 10187)); val h = A11yHold(f, { 0L })
        h.begin(); f.list = mutableListOf(10187)
        h.onAppChange(null)
        assertEquals(listOf(10187, 2000), f.list)
    }

    @Test fun `an unreadable list is never written from, even with an app set`() {
        val f = object : A11yUidAccess { var w = 0; override fun readDump(): String? = null; override fun write(uids: List<Int>): Int { w++; return 0 } }
        val h = A11yHold(f, { 0L })
        h.onAppChange(setOf(10320))
        assertEquals(0, f.w)
    }

    // ---- D: ownership, closed, marker ----

    @Test fun `end after a call that found 2000 already on the list removes nothing`() {
        val f = Fake(mutableListOf(10320, 2000)); val h = A11yHold(f, { 0L })
        h.begin(); h.end()
        assertEquals(0, f.writes)
        assertEquals(listOf(10320, 2000), f.list)
        assertTrue(h.diagnostics().contains("NOT_OURS"))
    }

    @Test fun `a re-assert after the end is a logged no-op and writes nothing`() {
        val f = Fake(mutableListOf(10320)); val h = A11yHold(f, { 0L })
        h.begin(); h.end()
        val writes = f.writes
        assertEquals(A11yUidKeeper.Outcome.Failed(A11yWord.CLOSED), h.reassert(A11yWord.GUARD))
        h.onAppChange(setOf(10320))
        assertEquals(writes, f.writes)
        assertEquals(listOf(10320), f.list)
        assertTrue(h.diagnostics().contains("CLOSED"))
    }

    @Test fun `a queued re-assert that runs after the end writes nothing`() {
        val f = Fake(mutableListOf(10320)); val q = Queue()
        val h = A11yHold(f, { 0L }, 0L, q::post)
        h.begin(); q.step()
        h.confirmOn(A11yWord.NEAR_SILENCED)   // queued
        h.end()
        val writes = f.writes
        while (q.step()) Unit
        assertEquals(writes, f.writes)
    }

    @Test fun `stale cleanup removes 2000 only with our marker and no live uid 2000 capture`() {
        val a = Fake(mutableListOf(10320, 2000))
        assertEquals(A11yWord.NO_MARKER, A11yHold.cleanStale(a, Marker(false), { false }, { 0L }))
        assertEquals(listOf(10320, 2000), a.list)
        val b = Fake(mutableListOf(10320, 2000))
        assertEquals(A11yWord.SHELL_CAPTURE_LIVE, A11yHold.cleanStale(b, Marker(true), { true }, { 0L }))
        assertEquals(A11yWord.SHELL_CAPTURE_LIVE, A11yHold.cleanStale(b, Marker(true), { null }, { 0L }))
        assertEquals(listOf(10320, 2000), b.list)
        val m = Marker(true); val c = Fake(mutableListOf(10320, 2000))
        assertEquals(A11yWord.REMOVED, A11yHold.cleanStale(c, m, { false }, { 0L }))
        assertEquals(listOf(10320), c.list)
        assertFalse("the marker is cleared with the removal", m.set)
        A11yHold.takeStartupNote()
    }

    @Test fun `the marker is set when we add 2000 and cleared when we take it off`() {
        val m = Marker(); val f = Fake(mutableListOf(10320))
        val h = A11yHold(f, { 0L }, A11yHold.BEGIN_WAIT_MS, { _, r -> r.run() }, m)
        h.begin(); assertTrue(m.set)
        h.end(); assertFalse(m.set)
    }

    // ---- evidence, payload, gate ----

    @Test fun `a give-up evidence can never be hidden by a kept-re-taking line, and carries the real cause and re-take number`() {
        val kept = MicYield.evidenceLine(MicYield.ClientState("com.whatsapp", "MIC", true), 5_000, 2, 30, MicYield.Action.KEEP)
        val gaveUp = GuardEvidence.line(A11yWord.QUIRK, 9_000, 3)
        val picked = GuardEvidence.pick(kept, gaveUp)
        assertTrue(MicYield.wasYielded(picked))
        assertTrue(picked, picked.contains("QUIRK") && picked.contains("re-take #3"))
        assertEquals(kept, GuardEvidence.pick(kept, ""))
        assertEquals(com.baba.callvault.R.string.voip_mic_sharing_ignored_warning, MicYield.noticeFor(picked))
        assertEquals(com.baba.callvault.R.string.voip_mic_yielded_warning, MicYield.noticeFor(GuardEvidence.line(A11yWord.GUARD_GAVE_UP, 1, 1)))
        assertEquals("only a real quirk gets the sharing text", com.baba.callvault.R.string.voip_mic_yielded_warning, MicYield.noticeFor(GuardEvidence.line(A11yWord.NO_LIST, 1, 1)))
    }

    @Test fun `the payload is versioned, capped and never trusted`() {
        assertEquals(A11yPayload.Parsed("app_observer", setOf(10187, 10320)), A11yPayload.parse(A11yPayload.encode("app_observer", setOf(10320, 10187))))
        assertEquals(A11yPayload.Parsed("call_start", emptySet()), A11yPayload.parse(A11yPayload.encode("call_start", emptySet())))
        assertNull(A11yPayload.parse(A11yPayload.encode("call_start", null)).apps)
        assertNull(A11yPayload.parse("v1;app_observer;apps=1,x").apps)
        assertNull(A11yPayload.parse("v1;app_observer;apps=" + (1..65).joinToString(",")).apps)
        assertEquals(A11yPayload.Parsed("unknown", null), A11yPayload.parse("v2;app_observer;apps=1"))
        assertEquals(A11yPayload.Parsed("unknown", null), A11yPayload.parse(null))
        assertEquals("unknown", A11yPayload.parse("v1;rm -rf;apps=1").reason)
    }

    @Test fun `the no-list gate blocks on any active capture by another app, only the A11Y path narrows to the call app`() {
        val whatsapp = VoipCallCandidates.RawCap(10443, 1, false, true)
        val noList = MicPath(A11yWord.NO_LIST, A11yWord.FAILED_UNREADABLE)
        assertNull(OtherCaptures.targetUid(noList, 10417))
        assertEquals(10417, OtherCaptures.targetUid(MicPath(A11yWord.A11Y, A11yWord.LIST_CONFIRMED), 10417))
        assertNull(OtherCaptures.targetUid(MicPath(A11yWord.A11Y, A11yWord.LIST_CONFIRMED), VoipAppIdentity.UID_UNKNOWN))
        assertTrue(OtherCaptures.read(listOf(whatsapp), 2000, OtherCaptures.targetUid(noList, 10417)) is OtherCaptures.Reading.Live)
        assertTrue(OtherCaptures.read(listOf(whatsapp), 2000, OtherCaptures.targetUid(MicPath(A11yWord.A11Y, A11yWord.LIST_CONFIRMED), 10417)) === OtherCaptures.Reading.None)
    }
}
