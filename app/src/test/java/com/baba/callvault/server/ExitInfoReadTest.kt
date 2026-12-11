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

    /**
     * The real layout (test resource exit-info/android14-emulator-settings.txt, captured from an Android 14 emulator): importance, pss, rss,
     * description, state and trace on ONE line; process, reason, subreason and status on another. Only the field VALUES below are the
     * phone-kill texts from the reporters' logs; the line shapes are copied from that capture, never invented.
     */
    private val dump = """
        ACTIVITY MANAGER PROCESS EXIT INFO (dumpsys activity exit-info)
        Last Timestamp of Persistence Into Persistent Storage: 2026-11-28 07:32:31.083
          package: com.baba.callvault
            Historical Process Exit for uid=10375
                ApplicationExitInfo #0:
                  timestamp=2026-12-06 10:01:28.123 pid=23404 realUid=10375 packageUid=10375 definingUid=10375 user=0
                  process=com.baba.callvault reason=13 (OTHER) subreason=0 (UNKNOWN) status=0
                  importance=125 pss=100MB rss=200MB description=iAwareR[SmartClean] -1ms(fg-service) state=fg-service trace=null
                ApplicationExitInfo #1:
                  timestamp=2026-12-05 16:38:12.000 pid=22100 realUid=10375 packageUid=10375 definingUid=10375 user=0
                  process=com.baba.callvault:drive reason=2 (SIGNALED) subreason=0 (UNKNOWN) status=9
                  importance=400 pss=1MB rss=2MB description=iAwareR[LowMemQuick](fg-service) -1ms state=cch trace=null
                ApplicationExitInfo #2:
                  timestamp=2026-12-04 08:00:00.500 pid=21000 realUid=10375 packageUid=10375 definingUid=10375 user=0
                  process=com.baba.callvault reason=10 (USER REQUESTED) subreason=21 (FORCE STOP) status=0
                  importance=100 pss=1MB rss=2MB description=[FORCE STOP] stop com.baba.callvault due to from pid 2959 (system) iAwareR[PowerGenie abnormal cpu load] -1ms state=empty trace=null
    """.trimIndent()

    private fun realCapture(): String =
        requireNotNull(javaClass.classLoader!!.getResourceAsStream("exit-info/android14-emulator-settings.txt")) { "fixture missing" }
            .bufferedReader().readText()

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
        assertEquals(400, recs[1].importance)
        assertEquals("iAwareR[LowMemQuick](fg-service) -1ms", recs[1].description)
        assertEquals(10, recs[2].reason)
        assertEquals(100, recs[2].importance)
        assertEquals("[FORCE STOP] stop $pkg due to from pid 2959 (system) iAwareR[PowerGenie abnormal cpu load] -1ms", recs[2].description)
    }

    @Test
    fun `the real emulator capture is read with its importance and description (GP-H2)`() {
        val recs = ExitInfoRead.parseDump(realCapture(), utc)
        assertEquals(1, recs.size)
        val r = recs.single()
        assertEquals(939, r.pid)
        assertEquals(10, r.reason)
        assertEquals("com.android.settings", r.processName)
        assertEquals("importance was on the line after the reason line", 100, r.importance)
        assertEquals("stop com.android.settings due to from pid 2587", r.description)
        assertEquals(java.time.OffsetDateTime.parse("2026-12-07T15:32:39.165Z").toInstant().toEpochMilli(), r.atMillis)
    }

    @Test
    fun `a real user stop read from a real dump is a user stop, not a background kill`() {
        val r = ExitInfoRead.parseDump(realCapture(), utc).single()
        val result = ExitInfoRead.resultOf(listOf(r), ExitInfoRead.Source.DUMPSYS, "com.android.settings", setOf(939), r.atMillis + 1_000)
        assertEquals(com.baba.callvault.system.health.OemKillText.CauseKind.USER, result.cause?.kind)
    }

    @Test
    fun `a phone kill read from a dump is the phone's, with the description cut before its state field`() {
        val r = ExitInfoRead.parseDump(dump, utc).first()
        val result = ExitInfoRead.resultOf(listOf(r), ExitInfoRead.Source.DUMPSYS, pkg, setOf(23404), r.atMillis + 1_000)
        assertEquals(com.baba.callvault.system.health.OemKillText.CauseKind.OEM_AUTO, result.cause?.kind)
    }

    @Test
    fun `a description with no state or trace fields is taken to the end of its line`() {
        val old = "ApplicationExitInfo #0:\n timestamp=2026-12-06 10:01:28 pid=1\n process=a reason=13 (OTHER) subreason=0 status=0\n importance=125 description=OneKeyClean"
        val recs = ExitInfoRead.parseDump(old, utc)
        assertEquals("OneKeyClean", recs.single().description)
        assertEquals(125, recs.single().importance)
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

    // ---- the two routes and what they say when they fail (GP-M4) ----

    private fun ok(vararg r: ExitRecord, route: ExitInfoRead.Source = ExitInfoRead.Source.BINDER) =
        ExitInfoRead.Fetch(r.toList(), ExitInfoRead.Attempt(route, ExitInfoRead.Outcome.READ))

    private fun failed(route: ExitInfoRead.Source, outcome: ExitInfoRead.Outcome, error: Throwable? = null) =
        ExitInfoRead.Fetch(null, ExitInfoRead.Attempt(route, outcome, error))

    @Test
    fun `a binder route that threw is named, and the dumpsys route is then tried`() {
        val boom = SecurityException("no")
        val death = rec(500_000, 23404, "iAwareR[SmartClean]")
        val result = ExitInfoRead.readFrom(
            { failed(ExitInfoRead.Source.BINDER, ExitInfoRead.Outcome.THREW, boom) },
            { ok(death, route = ExitInfoRead.Source.DUMPSYS) },
            pkg, setOf(23404), 505_000,
        )
        assertEquals(ExitInfoRead.Source.DUMPSYS, result.source)
        assertEquals(listOf(ExitInfoRead.Outcome.THREW, ExitInfoRead.Outcome.READ), result.attempts.map { it.outcome })
        assertEquals(boom, result.attempts.first().error)
    }

    @Test
    fun `both routes failing is unreadable and says why for each`() {
        val result = ExitInfoRead.readFrom(
            { failed(ExitInfoRead.Source.BINDER, ExitInfoRead.Outcome.THREW, IllegalStateException()) },
            { failed(ExitInfoRead.Source.DUMPSYS, ExitInfoRead.Outcome.EMPTY) },
            pkg, emptySet(), 1L,
        )
        assertFalse(result.readable)
        assertEquals(listOf(ExitInfoRead.Source.BINDER, ExitInfoRead.Source.DUMPSYS), result.attempts.map { it.route })
        assertEquals(listOf(ExitInfoRead.Outcome.THREW, ExitInfoRead.Outcome.EMPTY), result.attempts.map { it.outcome })
    }

    @Test
    fun `an interrupted binder route stops the read, so dumpsys is not tried (Kotlin M1)`() {
        var dumpTried = false
        val result = ExitInfoRead.readFrom(
            { failed(ExitInfoRead.Source.BINDER, ExitInfoRead.Outcome.INTERRUPTED, InterruptedException()) },
            { dumpTried = true; ok(route = ExitInfoRead.Source.DUMPSYS) },
            pkg, emptySet(), 1L,
        )
        assertFalse(dumpTried)
        assertFalse(result.readable)
        assertEquals(ExitInfoRead.Outcome.INTERRUPTED, result.attempts.single().outcome)
    }
}
