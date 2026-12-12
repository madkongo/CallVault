/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.app.ApplicationExitInfo
import com.baba.callvault.system.health.ExitEvents.Event
import com.baba.callvault.system.health.ExitEvents.Kind
import com.baba.callvault.system.health.KillReport.Reason
import com.baba.callvault.system.health.KillReport.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** W3-G07 §5.5: three anchored kills in 24 hours are one message; its words and where it goes. */
class KillReportTest {

    private val hour = 60L * 60 * 1000
    private val now = 100 * hour
    private fun kill(ago: Long, reason: Int = ApplicationExitInfo.REASON_OTHER) = Event(now - ago, Kind.BACKGROUND_KILL, 125, reason)

    @Test
    fun `fewer than three kills in 24 hours is no message`() {
        assertNull(KillReport.decide(listOf(kill(hour), kill(2 * hour)), now, 0L))
        assertNull(KillReport.decide(emptyList(), now, 0L))
    }

    @Test
    fun `three kills in 24 hours is one message with a count`() {
        val message = KillReport.decide(listOf(kill(hour), kill(2 * hour), kill(3 * hour)), now, 0L)
        assertNotNull(message)
        assertEquals(3, message!!.count)
        assertNull("a fourth outside the window is not counted", KillReport.decide(listOf(kill(hour), kill(2 * hour), kill(25 * hour)), now, 0L))
    }

    @Test
    fun `crashes, force-stops and update kills are never counted as kills`() {
        val others = listOf(
            Event(now - hour, Kind.FORCE_STOP, 100, ApplicationExitInfo.REASON_USER_REQUESTED),
            Event(now - 2 * hour, Kind.CRASH, 125, ApplicationExitInfo.REASON_CRASH),
            Event(now - 3 * hour, Kind.APP_CHANGE, 125, ApplicationExitInfo.REASON_PACKAGE_UPDATED),
        )
        assertNull(KillReport.decide(others + kill(hour), now, 0L))
    }

    @Test
    fun `the reason words follow the codes`() {
        fun reasonOf(vararg codes: Int) = KillReport.decide(codes.mapIndexed { i, c -> kill((i + 1) * hour, c) }, now, 0L)!!.reason
        assertEquals(Reason.LOW_MEMORY, reasonOf(3, 3, 3))
        assertEquals(Reason.BATTERY_MANAGER, reasonOf(ApplicationExitInfo.REASON_SIGNALED, ApplicationExitInfo.REASON_OTHER, ApplicationExitInfo.REASON_FREEZER))
        assertEquals(Reason.RESOURCES, reasonOf(9, 9, 9))
        assertEquals(Reason.SEVERAL, reasonOf(3, 13, 9))
    }

    @Test
    fun `an unreadable history or a closed card shows nothing until a newer kill`() {
        assertNull(KillReport.decide(null, now, 0L))
        val kills = listOf(kill(hour), kill(2 * hour), kill(3 * hour))
        assertNull(KillReport.decide(kills, now, now - hour))
        assertNotNull(KillReport.decide(kills + kill(10 * 60_000L), now, now - hour))
    }

    @Test
    fun `the message goes through the down notice while it is up and to Home otherwise`() {
        val message = KillReport.decide(listOf(kill(hour), kill(2 * hour), kill(3 * hour)), now, 0L)
        assertEquals(Surface.NONE, KillReport.surface(null, false))
        assertEquals(Surface.DOWN_NOTICE, KillReport.surface(message, true))
        assertEquals(Surface.HOME_CARD, KillReport.surface(message, false))
        assertEquals("an unreadable notification list shows the card: at worst twice, never neither", Surface.HOME_CARD, KillReport.surface(message, null))
    }
}
