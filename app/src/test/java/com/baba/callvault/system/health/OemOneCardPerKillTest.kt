/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.app.ApplicationExitInfo
import com.baba.callvault.server.ExitInfoRead
import com.baba.callvault.system.health.AppStopHistory.ExitRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #533 round 4 (emulator run 2026-12-07): one phone kill is ONE card. The four things that read the app's exit records (the
 * "You stopped CallVault" card, the "force-stopped N times" card, the "stopped in the background N times" card and the phone-kill notice)
 * must never claim the same kill. Each row is a record shape from a reporter's log or from AOSP; the matrix runs every one through all four.
 */
class OemOneCardPerKillTest {

    private val pkg = "com.baba.callvault"
    private val now = 1_000_000_000L
    private val at = now - 60_000L

    private fun rec(reason: Int, text: String?, importance: Int?, pid: Int = 4242) = ExitRecord(at, reason, text, pid, pkg, importance)

    private class Claims(val userStopCard: Boolean, val forceStopCard: Boolean, val backgroundKillCard: Boolean, val phoneNotice: Boolean) {
        val count get() = listOf(userStopCard, forceStopCard, backgroundKillCard, phoneNotice).count { it }
    }

    private fun claims(records: List<ExitRecord>): Claims {
        val events = ExitEvents.read(records, pkg).events
        return Claims(
            userStopCard = UserStopNotice.stopForCard(records, 0L, now) != null,
            forceStopCard = ForceStopReport.recent(events, now).isNotEmpty(),
            backgroundKillCard = KillReport.recent(events, now).isNotEmpty(),
            phoneNotice = OemKillNotice.consider(records, pkg).isNotEmpty(),
        )
    }

    private val user10 = ApplicationExitInfo.REASON_USER_REQUESTED
    private val other13 = ApplicationExitInfo.REASON_OTHER
    private val signaled2 = ApplicationExitInfo.REASON_SIGNALED
    private val lowMemory3 = ApplicationExitInfo.REASON_LOW_MEMORY

    /** Record shapes the phone itself produces, anchored (a service was running) or force-stop records. */
    private val phoneKills: Map<String, ExitRecord> = mapOf(
        "Honor SmartClean as a plain kill (reason 13)" to rec(other13, "iAwareR[SmartClean] -1ms(fg-service)", 125),
        "Honor SmartClean recorded as a force stop by the system" to rec(user10, "[FORCE STOP] stop $pkg due to from pid 2959 (system) iAwareR[SmartClean] -1ms", 125),
        "Honor SmartClean force stop, no caller named" to rec(user10, "[FORCE STOP] iAwareR[SmartClean] -1ms(fg-service)", 125),
        "Honor PowerGenie force stop" to rec(user10, "[FORCE STOP] stop $pkg due to from pid 2959 (system) iAwareR[PowerGenie abnormal cpu load] -1ms", 400),
        "Honor LowMem as a signaled kill" to rec(signaled2, "iAwareR[LowMem](fg-service) -1ms", 125),
        "Honor LowMem recorded as a force stop" to rec(user10, "[FORCE STOP] stop $pkg due to from pid 2959 (system) iAwareR[LowMem] -1ms", 125),
        "Xiaomi lock-screen clean" to rec(user10, "LockScreenClean", 400),
        "Xiaomi Clear all in Recents" to rec(other13, "OneKeyClean", 125),
        "vivo single-cleaner force stop" to rec(user10, "[FORCE STOP] stop $pkg due to single-cleaner", 125),
        "vivo cleaner low-memory kill" to rec(lowMemory3, "cleaner", 125),
        "ColorOS game memory kill" to rec(other13, "[UNKNOWN] grp(gameLowFree)[(fg-service){fg-service}]", 125),
    )

    @Test
    fun `every phone kill is claimed by the phone notice and by nothing else`() {
        for ((name, record) in phoneKills) {
            val c = claims(listOf(record))
            assertTrue("$name: the phone notice must tell it", c.phoneNotice)
            assertEquals("$name: only the phone notice may claim it (user stop ${c.userStopCard}, force stops ${c.forceStopCard}, background kills ${c.backgroundKillCard})", 1, c.count)
        }
    }

    @Test
    fun `a plain memory kill no phone feature names stays with the background-kill card alone`() {
        val c = claims(listOf(rec(other13, "normal_mem_pressure", 125)))
        assertTrue(c.backgroundKillCard)
        assertEquals(1, c.count)
    }

    @Test
    fun `a real user stop is the user's card only, and never the phone's`() {
        for (text in listOf(
            "stop $pkg due to from pid 2587",
            "[FORCE STOP] stop $pkg due to from pid 3011 (com.android.settings)",
            "[FORCE STOP] stop $pkg due to from pid 3011 (com.android.settings) iAwareR[PowerGenie x] -1ms",
            "[STOP APP] fully stop $pkg/0 by user request",
        )) {
            val c = claims(listOf(rec(user10, text, 125)))
            assertTrue(text, c.userStopCard)
            assertEquals(text, false, c.phoneNotice)
            assertEquals(text, false, c.backgroundKillCard)
        }
    }

    @Test
    fun `an adb force stop read through the debug seam is the phone's kill for every card, as on a real phone`() {
        val adb = rec(user10, "stop $pkg due to from pid 2587", 125)
        val faked = ExitInfoRead.withFake(listOf(adb), pkg, "iAwareR[SmartClean] -1ms(fg-service)")
        val c = claims(faked)
        assertTrue(c.phoneNotice)
        assertEquals("the seam must not leave the user-stop or force-stop cards behind", 1, c.count)
        val without = claims(listOf(adb))
        assertTrue("without the seam it is a user stop", without.userStopCard)
    }

    @Test
    fun `three seam kills do not make a force-stop card or a background-kill card`() {
        val records = (1..4).map { i -> ExitRecord(at - i * 600_000L, user10, "stop $pkg due to from pid 2587", 100 + i, pkg, 125) }
        val faked = records.fold(emptyList<ExitRecord>()) { acc, r -> acc + ExitInfoRead.withFake(listOf(r), pkg, "iAwareR[SmartClean] -1ms(fg-service)") }
        val events = ExitEvents.read(faked, pkg).events
        assertTrue(KillReport.decide(events, now, 0L) == null)
        assertTrue(ForceStopReport.recent(events, now).isEmpty())
    }
}
