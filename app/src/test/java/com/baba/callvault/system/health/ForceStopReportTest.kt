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
import com.baba.callvault.system.health.ForceStopReport.Card
import com.baba.callvault.system.health.ForceStopReport.Stopper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** W3-G07 §5.4: every row of the force-stop table, and a package is named only when positively identified. */
class ForceStopReportTest {

    private val hour = 60L * 60 * 1000
    private val now = 100 * hour
    private fun stop(ago: Long, text: String? = null) = Event(now - ago, Kind.FORCE_STOP, 100, ApplicationExitInfo.REASON_USER_REQUESTED, text)
    private val aStopper = Stopper("com.vendor.stopper", "Stopper")
    private val bStopper = Stopper("com.other.freezer", "Freezer")

    @Test
    fun `zero or one force-stop in 24 hours shows no card here`() {
        assertEquals(Card.None, ForceStopReport.decide(emptyList(), now, 0L, emptyList()))
        assertEquals(Card.None, ForceStopReport.decide(listOf(stop(hour)), now, 0L, emptyList()))
    }

    @Test
    fun `two force-stops with no named stopper show the unidentified card`() {
        val card = ForceStopReport.decide(listOf(stop(hour), stop(2 * hour)), now, 0L, emptyList()) as Card.Show
        assertEquals(2, card.count)
        assertTrue(card.named.isEmpty())
        assertEquals(ForceStopReport.Identified.NO, ForceStopReport.identifiedOf(card.named))
    }

    @Test
    fun `one installed stopper is named and several get the generic sentence`() {
        val events = listOf(stop(hour), stop(2 * hour))
        val one = ForceStopReport.decide(events, now, 0L, listOf(aStopper)) as Card.Show
        assertEquals(ForceStopReport.Identified.YES, ForceStopReport.identifiedOf(one.named))
        assertEquals(listOf(aStopper), one.named)
        val many = ForceStopReport.decide(events, now, 0L, listOf(aStopper, bStopper)) as Card.Show
        assertEquals(ForceStopReport.Identified.MANY, ForceStopReport.identifiedOf(many.named))
    }

    @Test
    fun `an unreadable history shows no card`() {
        assertEquals(Card.None, ForceStopReport.decide(null, now, 0L, emptyList()))
    }

    @Test
    fun `a force-stop older than 24 hours does not count, and a kill is not a force-stop`() {
        assertEquals(Card.None, ForceStopReport.decide(listOf(stop(hour), stop(25 * hour)), now, 0L, emptyList()))
        val kill = Event(now - hour, Kind.BACKGROUND_KILL, 125, ApplicationExitInfo.REASON_OTHER)
        assertEquals(Card.None, ForceStopReport.decide(listOf(stop(hour), kill), now, 0L, emptyList()))
    }

    @Test
    fun `closing the card hides it until a newer force-stop`() {
        val events = listOf(stop(hour), stop(2 * hour))
        val newest = now - hour
        assertEquals(Card.None, ForceStopReport.decide(events, now, newest, emptyList()))
        val later = events + stop(30 * 60_000L)
        assertTrue(ForceStopReport.decide(later, now, newest, emptyList()) is Card.Show)
    }

    @Test
    fun `an exit text names a package other than ours, Settings, System UI and Shell`() {
        val text = "[FORCE STOP] stop com.baba.callvault due to com.vendor.stopper from pid 3887"
        assertEquals(listOf("com.vendor.stopper"), ForceStopReport.packagesNamedIn(text, "com.baba.callvault"))
        assertTrue(ForceStopReport.packagesNamedIn("fully stop com.baba.callvault/0 by user request", "com.baba.callvault").isEmpty())
        assertTrue(ForceStopReport.packagesNamedIn("stop x due to com.android.settings and com.android.systemui and com.android.shell", "x.y").isEmpty())
        assertTrue(ForceStopReport.packagesNamedIn(null, "x.y").isEmpty())
    }
}
