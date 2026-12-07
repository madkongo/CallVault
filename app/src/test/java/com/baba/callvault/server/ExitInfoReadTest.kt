/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.ExitInfoRead.Match
import com.baba.callvault.system.health.AppStopHistory.ExitRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/** BabApps #533 design 2.1: finding the death's exit record among the app's records, and the dumpsys fallback's grammar. */
class ExitInfoReadTest {

    private val pkg = "com.baba.callvault"
    private val utc = TimeZone.getTimeZone("UTC")

    private fun rec(at: Long, pid: Int, text: String?, reason: Int = 13, proc: String? = pkg, importance: Int? = 125) =
        ExitRecord(at, reason, text, pid, proc, importance)

    @Test
    fun `the exit with the app's known pid is the death`() {
        val old = rec(1_000, 11, "old")
        val death = rec(500_000, 23404, "iAwareR[SmartClean]")
        val pick = ExitInfoRead.pick(listOf(death, old), pkg, setOf(23404), diedAtWallMs = 505_000)
        assertEquals(death, pick.death)
        assertEquals(Match.PID, pick.match)
    }

    @Test
    fun `with no known pid the newest exit inside 60 s before to 5 s after the death is taken`() {
        val inWindow = rec(450_000, 9, "x")
        val tooOld = rec(300_000, 8, "y")
        val pick = ExitInfoRead.pick(listOf(inWindow, tooOld), pkg, emptySet(), diedAtWallMs = 500_000)
        assertEquals(inWindow, pick.death)
        assertEquals(Match.TIME, pick.match)
    }

    @Test
    fun `nothing in the window is not found`() {
        val pick = ExitInfoRead.pick(listOf(rec(10, 1, "z")), pkg, emptySet(), diedAtWallMs = 500_000)
        assertNull(pick.death)
        assertEquals(Match.NONE, pick.match)
    }

    @Test
    fun `another process of the app is never the death`() {
        val drive = rec(499_000, 23500, "iAwareK", proc = "$pkg:drive")
        val pick = ExitInfoRead.pick(listOf(drive), pkg, setOf(23500), diedAtWallMs = 500_000)
        assertNull(pick.death)
    }

    @Test
    fun `a newer user force stop after the death is flagged`() {
        val death = rec(500_000, 23404, "iAwareR[SmartClean]")
        val later = rec(600_000, 23600, "[FORCE STOP] stop $pkg due to from pid 3011 (com.android.settings)", reason = 10)
        val pick = ExitInfoRead.pick(listOf(later, death), pkg, setOf(23404), diedAtWallMs = 505_000)
        assertEquals(death, pick.death)
        assertTrue(pick.newerUser)
    }

    @Test
    fun `a newer oem kill is not a user stop`() {
        val death = rec(500_000, 23404, "iAwareR[SmartClean]")
        val later = rec(600_000, 23600, "iAwareR[LowMem](fg-service) -1ms", reason = 2)
        assertFalse(ExitInfoRead.pick(listOf(later, death), pkg, setOf(23404), 505_000).newerUser)
    }

    @Test
    fun `an unknown pid hit by an old record still needs the time to fit`() {
        // pid matches but the record is a stale one from another run (pid reuse): outside any plausible window.
        val stale = rec(1_000, 23404, "old")
        val pick = ExitInfoRead.pick(listOf(stale), pkg, setOf(23404), diedAtWallMs = 10_000_000)
        assertNull(pick.death)
    }

    private val dump = """
        Process Exit Info
          Last exit info for package com.baba.callvault:
            ApplicationExitInfo #0:
             timestamp=2026-12-06 10:01:28.123 pid=23404 realUid=10375 packageUid=10375 definingUid=10375 user=0
             process=com.baba.callvault reason=13 (OTHER) subreason=0 (UNKNOWN) status=0 importance=125
             pss=100MB rss=200MB
             description=iAwareR[SmartClean] -1ms(fg-service)
            ApplicationExitInfo #1:
             timestamp=2026-12-05 16:38:12.000 pid=22100 realUid=10375 packageUid=10375 definingUid=10375 user=0
             process=com.baba.callvault:drive reason=2 (SIGNALED) subreason=0 (UNKNOWN) status=9 importance=400
             description=iAwareR[LowMemQuick](fg-service) -1ms
            ApplicationExitInfo #2:
             timestamp=2026-12-04 08:00:00.500 pid=21000 realUid=10375 packageUid=10375 definingUid=10375 user=0
             process=com.baba.callvault reason=10 (USER_REQUESTED) subreason=0 (UNKNOWN) status=0 importance=100
             description=[FORCE STOP] stop com.baba.callvault due to from pid 2959 (system) iAwareR[PowerGenie abnormal cpu load] -1ms
    """.trimIndent()

    @Test
    fun `the dumpsys grammar gives one record per block with its fields`() {
        val recs = ExitInfoRead.parseDump(dump, utc)
        assertEquals(3, recs.size)
        assertEquals(23404, recs[0].pid)
        assertEquals(13, recs[0].reason)
        assertEquals(125, recs[0].importance)
        assertEquals(pkg, recs[0].processName)
        assertEquals("iAwareR[SmartClean] -1ms(fg-service)", recs[0].description)
        assertEquals(java.time.OffsetDateTime.parse("2026-12-06T10:01:28.123Z").toInstant().toEpochMilli(), recs[0].atMillis)
        assertEquals("$pkg:drive", recs[1].processName)
        assertEquals(10, recs[2].reason)
        assertTrue(recs[2].description!!.contains("PowerGenie"))
    }

    @Test
    fun `an empty or foreign-format dump gives no records, which the caller reads as unreadable`() {
        assertTrue(ExitInfoRead.parseDump("", utc).isEmpty())
        assertTrue(ExitInfoRead.parseDump("Unable to find package", utc).isEmpty())
    }

    @Test
    fun `a block with no timestamp or reason is skipped, not guessed`() {
        val broken = "ApplicationExitInfo #0:\n description=x\nApplicationExitInfo #1:\n timestamp=2026-12-06 10:01:28 pid=1\n process=a reason=13 (OTHER) importance=125\n description=ok"
        val recs = ExitInfoRead.parseDump(broken, utc)
        assertEquals(1, recs.size)
        assertEquals("ok", recs[0].description)
    }

    @Test
    fun `the debug seam turns only the app's newest main-process exit into the phone's kill`() {
        val newest = rec(500_000, 23404, "stop $pkg due to from pid 4242", reason = 10, importance = 100)
        val older = rec(400_000, 23000, "old")
        val drive = rec(600_000, 23500, "drive", proc = "$pkg:drive")
        val out = ExitInfoRead.withFake(listOf(drive, newest, older), pkg, "iAwareR[SmartClean] -1ms(fg-service)")
        assertEquals(13, out[1].reason)
        assertEquals("iAwareR[SmartClean] -1ms(fg-service)", out[1].description)
        assertEquals(125, out[1].importance)
        assertEquals("the copier's exit is left alone", drive, out[0])
        assertEquals(older, out[2])
        assertEquals("no text, no change", listOf(drive, newest, older), ExitInfoRead.withFake(listOf(drive, newest, older), pkg, null))
        assertEquals(listOf(drive, newest, older), ExitInfoRead.withFake(listOf(drive, newest, older), pkg, "  "))
    }
}
