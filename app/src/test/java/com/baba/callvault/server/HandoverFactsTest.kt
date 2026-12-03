/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.HandoverFacts.ChildState
import com.baba.callvault.server.HandoverFacts.LeftAt
import com.baba.callvault.server.SideloadHandoverRunner.Event
import com.baba.callvault.server.SideloadHandoverRunner.Stage
import com.baba.callvault.system.diagnostics.HandoverLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** W5 G04-D2 §2.13: the app-side lines HO_CHILD, HO_STAYED, HO_HANDLE_LOST and HO_LATE_START, from the closed facts to the always-on text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HandoverFactsTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @After fun reset() { HandoverStore.writeMark(app, Stage.NONE, -1, 0) }

    @Test fun `the child dump maps to closed states and anything unknown is unreadable, never fine`() {
        assertEquals(ChildState.NONE, HandoverFacts.childOf("none"))
        assertEquals(ChildState.RUNNING, HandoverFacts.childOf("running"))
        assertEquals(ChildState.EXITED_OK, HandoverFacts.childOf("exit:0"))
        assertEquals(ChildState.EXITED_FAILED, HandoverFacts.childOf("exit:1"))
        assertEquals(ChildState.EXITED_FAILED, HandoverFacts.childOf("exit:137"))
        assertEquals(ChildState.UNREADABLE, HandoverFacts.childOf("exit:abc"))
        assertEquals(ChildState.UNREADABLE, HandoverFacts.childOf(""))
        assertEquals(ChildState.UNREADABLE, HandoverFacts.childOf(null))
    }

    @Test fun `the four new events render as typed lines with a code or a number, no path and no free text`() {
        val lines = listOf(
            Event.Child(ChildState.EXITED_FAILED), Event.Stayed, Event.HandleLost(LeftAt.AFTER_STARTED), Event.LateStart(1_200L), Event.LateStart(null),
        ).map { HandoverLog.lineOf(it).render() }
        assertTrue(lines[0], lines[0].contains("EXITED_FAILED"))
        assertTrue(lines[2], lines[2].contains("AFTER_STARTED"))
        assertTrue(lines[3], lines[3].contains("1200"))
        assertTrue(lines[4], lines[4].contains("unknown"))
        lines.forEach { assertTrue(it, it.startsWith("sideload hand-over")); assertFalse(it, it.contains("/data/app")) }
    }

    @Test fun `a mark left by a dead process is told once as handle lost, before or after the ask, and then cleared`() {
        val told = mutableListOf<Event>()
        HandoverStore.writeMark(app, Stage.STARTED, 10, 1, procStart = -5L)
        SideloadHandoverWiring.reportLeftMark(app) { told += it }
        assertEquals(listOf<Event>(Event.HandleLost(LeftAt.AFTER_STARTED)), told)
        SideloadHandoverWiring.reportLeftMark(app) { told += it }
        assertEquals("told once", 1, told.size)

        HandoverStore.writeMark(app, Stage.ASKED, 10, 1, procStart = -5L)
        SideloadHandoverWiring.reportLeftMark(app) { told += it }
        assertEquals(Event.HandleLost(LeftAt.BEFORE_ANSWER), told.last())
    }

    @Test fun `no mark, no line`() {
        val told = mutableListOf<Event>()
        SideloadHandoverWiring.reportLeftMark(app) { told += it }
        assertTrue(told.isEmpty())
    }

    @Test fun `a successor that stayed is told, one that did not or did not answer is not`() {
        val told = mutableListOf<Event>()
        SideloadHandoverWiring.reportStayed({ "1" }) { told += it }
        assertEquals(listOf<Event>(Event.Stayed), told)
        SideloadHandoverWiring.reportStayed({ "0" }) { told += it }
        SideloadHandoverWiring.reportStayed({ null }) { told += it }
        assertEquals(1, told.size)
        SideloadHandoverWiring.reportStayed({ error("dump threw") }) { told += it }
        assertEquals("a throwing read is not a stay and does not throw", 1, told.size)
    }

    @Test fun `late start is told by the phase at the arm, and only for a recorder that arrived by hand-over`() {
        val told = mutableListOf<Event>()
        fun go(by: Boolean, p: CallPhase.Phase, age: Long?) = SideloadHandoverWiring.reportLateStart(by, { p }, { age }) { told += it }
        go(false, CallPhase.Phase.ANSWERED, 500L)
        go(true, CallPhase.Phase.NONE, null)
        assertTrue(told.isEmpty())
        go(true, CallPhase.Phase.RINGING, null)
        go(true, CallPhase.Phase.ANSWERED, 2_500L)
        go(true, CallPhase.Phase.ANSWERED, null)
        assertEquals(listOf<Event>(Event.LateStart(0L), Event.LateStart(2_500L), Event.LateStart(null)), told)
    }

    @Test fun `an unreadable answer age is never turned into zero`() {
        assertNull(HandoverFacts.lateStartOf(CallPhase.Phase.ANSWERED, null)!!.ms)
        assertEquals(0L, HandoverFacts.lateStartOf(CallPhase.Phase.ANSWERED, -5L)!!.ms)
    }
}
