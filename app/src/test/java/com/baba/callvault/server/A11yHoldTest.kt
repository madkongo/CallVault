/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #522: the path of a call, decided from the read-back, logged once, and the stale cleanup at daemon start. */
class A11yHoldTest {
    private class Fake(var list: MutableList<Int>, var store: Boolean = true, var dumpOk: Boolean = true) : A11yUidAccess {
        val writes = ArrayList<List<Int>>()
        override fun readDump(): String? = if (!dumpOk) null else if (list.isEmpty()) "\tAccessibility UIDs: No UIDs present." else
            "\tAccessibility UIDs: \n" + list.mapIndexed { i, u -> "\t\tUID[$i]=$u" }.joinToString("\n")
        override fun write(uids: List<Int>): Int { writes += uids; if (store) list = uids.toMutableList(); return 0 }
    }

    private class Marker(var set: Boolean) : A11yMarker {
        override fun isSet() = set
        override fun set(): Boolean { set = true; return true }
        override fun clear() { set = false }
    }

    private var now = 0L
    private fun hold(f: Fake) = A11yHold(f, { now })

    @Test fun `a stored list is the A11Y path, said once with its reason`() {
        val h = hold(Fake(mutableListOf(10320))); h.begin()
        assertEquals(MicPath(A11yWord.A11Y, A11yWord.LIST_CONFIRMED), h.path)
        assertEquals(1, h.diagnostics().lines().count { it.startsWith("app-call mic path: A11Y (LIST_CONFIRMED)") })
    }

    @Test fun `a list that is not stored is the NO_LIST path with the failure as the reason`() {
        val h = hold(Fake(mutableListOf(), store = false)); h.begin()
        assertEquals(MicPath(A11yWord.NO_LIST, A11yWord.FAILED_NOT_STORED), h.path)
        assertTrue(h.diagnostics(), h.diagnostics().contains("app-call mic path: NO_LIST (FAILED_NOT_STORED)"))
    }

    @Test fun `an unreadable list is NO_LIST and nothing is written`() {
        val f = Fake(mutableListOf(10320), dumpOk = false)
        val h = hold(f); h.begin()
        assertEquals(A11yWord.FAILED_UNREADABLE, h.path.reason)
        assertTrue(f.writes.isEmpty())
    }

    @Test fun `the near re-take question is answered false when the list is not on, never true by default`() {
        val h = hold(Fake(mutableListOf(), store = false)); h.begin()
        assertFalse(h.confirmOn(A11yWord.BEFORE_RETAKE))
        assertFalse(h.confirmOn(A11yWord.NEAR_SILENCED))
    }

    @Test fun `evidence reads the list fresh, even inside the two-second window`() {
        val f = Fake(mutableListOf()); val h = hold(f); h.begin()
        f.list = mutableListOf(555) // rewritten by an accessibility change just now
        now += 100
        assertTrue(h.confirmOn(A11yWord.NEAR_SILENCED))
        assertEquals(listOf(555, 2000), f.list)
    }

    @Test fun `a re-assert that works turns a NO_LIST start into the A11Y path, a quirk is logged once`() {
        val f = Fake(mutableListOf(), store = false); val h = hold(f); h.begin()
        f.store = true
        assertTrue(h.reassert(A11yWord.GUARD).isOn)
        assertEquals(A11yWord.A11Y, h.path.path)
        h.markQuirk(); h.markQuirk()
        assertEquals(1, h.diagnostics().lines().count { it.startsWith("app-call mic path: QUIRK (A11Y_NOT_HONOURED)") })
    }

    @Test fun `the end takes only ours off, once, and a call that never set the list touches nothing`() {
        val f = Fake(mutableListOf(10320)); val h = hold(f)
        h.end()
        assertTrue(f.writes.isEmpty())
        h.begin(); h.end(); h.end()
        assertEquals(listOf(10320), f.list)
        assertEquals(2, f.writes.size) // one add, one removal
    }

    @Test fun `a stale 2000 from a crashed daemon is removed at start and the others kept`() {
        val f = Fake(mutableListOf(10320, 2000))
        A11yHold.cleanStale(f, Marker(true), { false }, { now })
        assertEquals(listOf(10320), f.list)
        assertTrue(A11yHold.takeStartupNote().contains("result=REMOVED"))
        assertEquals("", A11yHold.takeStartupNote())
    }

    @Test fun `nothing stale writes nothing and leaves no note`() {
        val f = Fake(mutableListOf(10320))
        A11yHold.cleanStale(f, Marker(true), { false }, { now })
        assertTrue(f.writes.isEmpty())
        assertEquals("", A11yHold.takeStartupNote())
    }

    // ---- BabApps #523 (matrix 5.2 item 7): what the recorder's own uid may do, said once, off the start thread ----

    @Test fun `the shell permissions are said once, after the path`() {
        val h = A11yHold(Fake(mutableListOf(10320)), { now }, shellPermissions = { A11yPermissions(PermAnswer.GRANTED, PermAnswer.DENIED) })
        h.begin()
        val lines = h.diagnostics().lines()
        val at = lines.indexOf("VoIP a11y shell permissions: capture-output=GRANTED concurrent-bypass=DENIED")
        assertTrue(lines.toString(), at >= 0)
        assertEquals(1, lines.count { it.startsWith("VoIP a11y shell permissions") })
        assertTrue(lines.toString(), lines.indexOfFirst { it.startsWith("app-call mic path") } in 0 until at)
    }

    @Test fun `a permission read that fails says why, and a throwing probe does not stop the start`() {
        val h = A11yHold(Fake(mutableListOf(10320)), { now }, shellPermissions = { A11yPermissions(PermAnswer.NO_METHOD, PermAnswer.NO_BINDER) })
        h.begin()
        assertTrue(h.diagnostics(), h.diagnostics().contains("capture-output=NO_METHOD concurrent-bypass=NO_BINDER"))
        val t = A11yHold(Fake(mutableListOf(10320)), { now }, shellPermissions = { throw IllegalStateException("boom") })
        t.begin()
        assertTrue(t.diagnostics(), t.diagnostics().contains("capture-output=THREW concurrent-bypass=THREW"))
        assertEquals(A11yWord.A11Y, t.path.path)
    }

    @Test fun `with no probe no permissions line is written`() {
        val h = hold(Fake(mutableListOf(10320))); h.begin()
        assertTrue(h.diagnostics(), !h.diagnostics().contains("shell permissions"))
    }

    @Test fun `a probe that blocks never delays begin() beyond its own wait, and the path is answered first`() {
        val release = java.util.concurrent.CountDownLatch(1)
        val entered = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val h = A11yHold(
                Fake(mutableListOf(10320)), { now }, beginWaitMs = 2_000L,
                post = { _, job -> pool.execute(job) },
                shellPermissions = { entered.countDown(); release.await(); A11yPermissions(PermAnswer.GRANTED, PermAnswer.GRANTED) },
            )
            val t0 = System.nanoTime()
            h.begin()
            val tookMs = (System.nanoTime() - t0) / 1_000_000
            assertTrue("the probe is running on the worker", entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("begin() returned while the probe still blocked (${tookMs}ms)", tookMs < 1_500)
            assertEquals(A11yWord.A11Y, h.path.path)
            assertTrue(!h.diagnostics().contains("shell permissions"))
            release.countDown()
            pool.shutdown(); assertTrue(pool.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(h.diagnostics().contains("shell permissions: capture-output=GRANTED"))
        } finally { release.countDown(); pool.shutdownNow() }
    }

    @Test fun `over its own cap a diagnostic line is dropped once with one capped line, and the core lines keep their room`() {
        val h = hold(Fake(mutableListOf(10320))); h.begin()
        repeat(A11yHold.MAX_DIAG_LINES + 10) { h.recordDiag(SafeLine.of(VoipLines.RT_A11Y_NEAR, Arg.code(A11yWord.TRUE), Arg.ms(it.toLong()))) }
        h.end()
        val lines = h.diagnostics().lines()
        assertEquals(1, lines.count { it == "VoIP a11y lines capped: CAP_DIAG" })
        assertTrue(lines.toString(), lines.any { it.startsWith("VoIP a11y REMOVE") })
    }
}
