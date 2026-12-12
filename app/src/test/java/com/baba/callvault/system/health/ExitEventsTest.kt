/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.app.ApplicationExitInfo
import com.baba.callvault.system.health.AppStopHistory.ExitRecord
import com.baba.callvault.system.health.ExitEvents.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** W3-G07 §5.3 (revision 4) and the r4 review's MEDIUM: records become events; only the main process counts; kills never chain. */
class ExitEventsTest {

    private val pkg = "com.baba.callvault"
    private val t0 = 1_000_000_000L
    private val forceStopText = "[FORCE STOP] stop com.baba.callvault due to from pid 3887"

    private fun rec(
        at: Long, reason: Int, process: String? = pkg, importance: Int? = 125, pid: Int = 100, text: String? = null,
    ) = ExitRecord(at, reason, text, pid, process, importance)

    private fun forceStop(at: Long, pid: Int = 100, process: String? = pkg, importance: Int? = 100) =
        rec(at, ApplicationExitInfo.REASON_USER_REQUESTED, process, importance, pid, forceStopText)

    private fun kill(at: Long, pid: Int, reason: Int = ApplicationExitInfo.REASON_OTHER, importance: Int? = 125, process: String? = pkg) =
        rec(at, reason, process, importance, pid)

    @Test
    fun `every reason code from 0 to 16 maps to a kind and an OEM code is unmapped`() {
        val expected = mapOf(
            ApplicationExitInfo.REASON_UNKNOWN to Kind.UNKNOWN,
            ApplicationExitInfo.REASON_EXIT_SELF to Kind.SELF,
            ApplicationExitInfo.REASON_SIGNALED to Kind.BACKGROUND_KILL,
            ApplicationExitInfo.REASON_LOW_MEMORY to Kind.BACKGROUND_KILL,
            ApplicationExitInfo.REASON_CRASH to Kind.CRASH,
            ApplicationExitInfo.REASON_CRASH_NATIVE to Kind.CRASH,
            ApplicationExitInfo.REASON_ANR to Kind.CRASH,
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE to Kind.CRASH,
            ApplicationExitInfo.REASON_PERMISSION_CHANGE to Kind.PERMISSION,
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE to Kind.BACKGROUND_KILL,
            ApplicationExitInfo.REASON_USER_STOPPED to Kind.USER_SWITCH,
            ApplicationExitInfo.REASON_DEPENDENCY_DIED to Kind.DEPENDENCY,
            ApplicationExitInfo.REASON_OTHER to Kind.BACKGROUND_KILL,
            ApplicationExitInfo.REASON_FREEZER to Kind.BACKGROUND_KILL,
            ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE to Kind.APP_CHANGE,
            ApplicationExitInfo.REASON_PACKAGE_UPDATED to Kind.APP_CHANGE,
        )
        expected.forEach { (code, kind) -> assertEquals("reason $code", kind, ExitEvents.kindOf(rec(t0, code))) }
        assertEquals("USER_REQUESTED with 'stop'", Kind.FORCE_STOP, ExitEvents.kindOf(forceStop(t0)))
        assertEquals(Kind.CLOSED_BY_YOU, ExitEvents.kindOf(rec(t0, ApplicationExitInfo.REASON_USER_REQUESTED, text = "remove task")))
        assertEquals(Kind.UNMAPPED, ExitEvents.kindOf(rec(t0, 9999)))
        assertEquals("all of 0..16 are covered by the table above plus USER_REQUESTED", 16, expected.size)
    }

    @Test
    fun `the copier, the locked process and an unnamed process are never counted`() {
        val result = ExitEvents.read(
            listOf(
                forceStop(t0, process = "$pkg:drive"),
                kill(t0 + 1, 7, process = "$pkg:locked"),
                forceStop(t0 + 2, process = null),
            ),
            pkg,
        )
        assertTrue(result.events.isEmpty())
        assertEquals(2, result.uncounted.otherProcess)
        assertEquals(1, result.uncounted.processUnknown)
    }

    @Test
    fun `three records for one force-stop are one event and two force-stops ten minutes apart are two`() {
        val one = ExitEvents.read(listOf(forceStop(t0, pid = 1), forceStop(t0 + 2_000, pid = 2), forceStop(t0 + 4_900, pid = 3)), pkg)
        assertEquals(1, one.events.size)
        assertEquals(t0, one.events.single().atMillis)
        val two = ExitEvents.read(listOf(forceStop(t0), forceStop(t0 + 10 * 60_000L)), pkg)
        assertEquals(2, two.events.size)
    }

    @Test
    fun `the merge window is anchored to the first record and never chained`() {
        // 0, 4.5, 9 s: the third is inside 5 s of the second but not of the first.
        val events = ExitEvents.read(listOf(forceStop(t0), forceStop(t0 + 4_500), forceStop(t0 + 9_000)), pkg).events
        assertEquals(2, events.size)
    }

    @Test
    fun `kills on new pids three seconds apart are five events, never one`() {
        val kills = (0 until 5).map { kill(t0 + it * 3_000L, pid = 200 + it) }
        assertEquals(5, ExitEvents.read(kills, pkg).events.size)
    }

    @Test
    fun `two kill records inside one second, or on the same pid, are one event`() {
        assertEquals(1, ExitEvents.read(listOf(kill(t0, 5), kill(t0 + 900, 6)), pkg).events.size)
        assertEquals(1, ExitEvents.read(listOf(kill(t0, 5), kill(t0 + 2_500, 5)), pkg).events.size)
        assertEquals(2, ExitEvents.read(listOf(kill(t0, 5), kill(t0 + 1_500, 6)), pkg).events.size)
    }

    @Test
    fun `a merged event keeps the earliest time and the most important importance`() {
        val event = ExitEvents.read(listOf(kill(t0 + 500, 6, importance = 125), kill(t0, 5, importance = 100)), pkg).events.single()
        assertEquals(t0, event.atMillis)
        assertEquals(100, event.importance)
    }

    @Test
    fun `the importance gate counts 125 and below and never 200, 400 or an unread value`() {
        val at = { n: Int -> t0 + n * 60_000L }
        val result = ExitEvents.read(
            listOf(
                kill(at(0), 1, importance = 100), kill(at(1), 2, importance = 125), kill(at(2), 3, importance = 200),
                kill(at(3), 4, importance = 400), kill(at(4), 5, importance = null),
            ),
            pkg,
        )
        assertEquals(2, result.events.size)
        assertEquals(3, result.uncounted.killNotAnchored)
    }

    @Test
    fun `a force-stop counts at any importance`() {
        assertEquals(1, ExitEvents.read(listOf(forceStop(t0, importance = 400)), pkg).events.size)
        assertEquals(1, ExitEvents.read(listOf(forceStop(t0, importance = null)), pkg).events.size)
    }

    @Test
    fun `the uncounted tally covers only records newer than the stamp, events cover all of them`() {
        val records = listOf(
            rec(t0, ApplicationExitInfo.REASON_CRASH), rec(t0 + 10, ApplicationExitInfo.REASON_CRASH),
            kill(t0 + 20, 1), rec(t0 + 30, 9999), rec(t0 + 31, 9999), rec(t0 + 32, 8888),
        )
        val result = ExitEvents.read(records, pkg, sinceMillis = t0)
        assertEquals("the record AT the stamp was already told", 1, result.uncounted.crash)
        assertEquals(1, result.events.size)
        assertEquals(mapOf(9999 to 2, 8888 to 1), result.uncounted.unmapped)
    }

    @Test
    fun `an empty history is an empty result and an empty tally`() {
        val result = ExitEvents.read(emptyList(), pkg)
        assertTrue(result.events.isEmpty())
        assertTrue(result.uncounted.isEmpty)
    }

    @Test
    fun `a healthy day raises nothing`() {
        val records = listOf(
            rec(t0, ApplicationExitInfo.REASON_OTHER, process = "$pkg:drive", importance = 400),
            rec(t0 + 1, ApplicationExitInfo.REASON_LOW_MEMORY, process = "$pkg:drive", importance = 400),
            rec(t0 + 2, ApplicationExitInfo.REASON_OTHER, process = "$pkg:drive", importance = 400),
            rec(t0 + 3, ApplicationExitInfo.REASON_LOW_MEMORY, process = "$pkg:drive", importance = 400),
            rec(t0 + 4, ApplicationExitInfo.REASON_OTHER, process = "$pkg:drive", importance = 400),
            rec(t0 + 5, ApplicationExitInfo.REASON_OTHER, process = "$pkg:locked", importance = 400),
            rec(t0 + 6, ApplicationExitInfo.REASON_CRASH),
            rec(t0 + 7, ApplicationExitInfo.REASON_PACKAGE_UPDATED),
        )
        val result = ExitEvents.read(records, pkg)
        assertTrue("no force-stop and no anchored kill", result.events.isEmpty())
        assertEquals(6, result.uncounted.otherProcess)
        assertEquals(1, result.uncounted.crash)
        assertEquals(1, result.uncounted.appChange)
        assertEquals(null, ForceStopReport.decide(result.events, t0 + 100, 0L, emptyList()).takeIf { it != ForceStopReport.Card.None })
        assertEquals(null, KillReport.decide(result.events, t0 + 100, 0L))
    }

    @Test
    fun `a swipe from Recents is never a kill`() {
        val swipes = (0 until 3).map { rec(t0 + it * 60_000L, ApplicationExitInfo.REASON_USER_REQUESTED, importance = 125, pid = 10 + it, text = "remove task") }
        val result = ExitEvents.read(swipes, pkg)
        assertTrue(result.events.isEmpty())
        assertEquals(3, result.uncounted.closedByYou)
        assertFalse(KillReport.decide(result.events, t0 + 1_000_000, 0L) != null)
    }
}
