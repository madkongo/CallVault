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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** BabApps #533: an event the phone's feature is named in is told by the phone-kill notice, so the 3-in-24 h card does not count it too. */
class KillReportOemTest {

    private val hour = 60L * 60 * 1000
    private val now = 100 * hour
    private fun kill(ago: Long, text: String?, reason: Int = ApplicationExitInfo.REASON_OTHER) = Event(now - ago, Kind.BACKGROUND_KILL, 125, reason, text)

    @Test
    fun `three named phone kills are not the unnamed-kill card`() {
        val named = listOf(kill(hour, "iAwareR[SmartClean] -1ms(fg-service)"), kill(2 * hour, "iAwareR[SmartClean] -1ms(fg-service)"), kill(3 * hour, "iAwareR[LowMem](fg-service) -1ms"))
        assertNull(KillReport.decide(named, now, 0L))
    }

    @Test
    fun `unnamed kills still make the card, and named ones do not add to its count`() {
        val mixed = listOf(kill(hour, null), kill(2 * hour, "AL_Kill : over 3 sec"), kill(3 * hour, "[KILL UID] Foreground kill"), kill(4 * hour, "iAwareR[SmartClean]"))
        assertEquals(3, KillReport.decide(mixed, now, 0L)!!.count)
    }

    @Test
    fun `a plain low-memory kill with no phone tag is still the unnamed card's`() {
        val plain = listOf(kill(hour, null, 3), kill(2 * hour, null, 3), kill(3 * hour, null, 3))
        assertNotNull(KillReport.decide(plain, now, 0L))
    }
}
