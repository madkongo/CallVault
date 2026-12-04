/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import org.robolectric.Shadows.shadowOf
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N2-019 r3 LEFT-1: a restart clears notification 4743 while the calls it told stay marked as seen, so a restart before the user looked must not
 * lose them. The last notice is kept ([UnlockToldRecord]); the next boot says it again once, or carries its calls into its own notice; a notice
 * the user dismissed or opened is not said again. Prevention, not a warning: the telling survives the restart.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BootUnlockRepostTest : BootUnlockRunBase() {
    private val firstCall = LogCall(boot + 10_000, number = "+14155550102")
    private val secondBoot = boot + 10 * 24 * 3_600_000L
    private fun toldText(count: Int) = app.resources.getQuantityString(R.plurals.g07c_notif_missed_text, count, count.toString())
    private fun text() = posted().single().extras.getString("android.text")

    /** The phone restarts: notifications are gone, and this boot's locked-boot step notes its own wall time. */
    private fun restart(vararg calls: LogCall, at: Long = secondBoot) {
        manager.cancelAll()
        LockedBootMirror.noteLockedBoot(app, at)
        LockedBootMirror.takeOutcome(app)
        logOf(*calls)
        runBlocking { BootUnlockGap.run(app, nowWallMs = at + elapsed, nowElapsedMs = elapsed, hooks = hooks()) }
    }

    private fun texts() = posted().map { it.extras.getString("android.text").orEmpty() }
    private val earlierMarker = "2023"

    @Test fun `a restart before the notice was seen does not lose its calls - the next boot says it again once, worded with its own date`() {
        logOf(firstCall)
        run()
        assertEquals(toldText(1), text())
        restart()
        val again = text().orEmpty()
        assertTrue("dated, never as if about this restart: $again", again.contains(earlierMarker))
        assertTrue(again, !again.contains(toldText(1)))
        assertTrue(log(), has(SafeLine.of(WdLines.BG_NOTICE_REPOSTED, Arg.count(1))))
        // A third boot does not say it a third time.
        restart(at = secondBoot + 10 * 24 * 3_600_000L)
        assertTrue("not a third time: ${posted().size}", posted().isEmpty())
        assertNull(UnlockToldRecord.read(app))
    }

    @Test fun `an earlier notice older than the age cap is dropped and said, not posted again (262)`() {
        logOf(firstCall)
        run()
        restart(at = boot + BootUnlockGap.REPOST_MAX_AGE_MS + 24 * 3_600_000L)
        assertTrue("too old to post: ${texts()}", posted().isEmpty())
        assertNull(UnlockToldRecord.read(app))
        assertTrue(log(), has(SafeLine.of(WdLines.BG_NOTICE_SKIPPED, Arg.code(BootUnlockGap.Skip.NOTICE_TOO_OLD))))
    }

    @Test fun `a restart with calls of its own tells only its own calls, and the earlier notice apart, never added into its number`() {
        logOf(firstCall)
        run()
        restart(LogCall(secondBoot + 10_000, number = "+14155550103"))
        val all = texts()
        assertEquals(all.toString(), 2, all.size)
        assertEquals("this restart's own notice counts only its own call", 1, all.count { it == toldText(1) })
        assertEquals("the earlier one is dated", 1, all.count { it.contains(earlierMarker) })
        assertEquals("the record is this boot's own telling", secondBoot, UnlockToldRecord.read(app)?.bootWallMs)
    }

    @Test fun `the record holds the boot that posted, even for a retry of an older window, and that notice is dated`() {
        val olderBoot = boot - 100_000_000L
        UnlockCountPending.keep(app, UnlockCountPending.Window(olderBoot, olderBoot + 120_000L, attempt = 1))
        logOf(LogCall(olderBoot + 10_000, number = "+14155550102"))
        retry(atWallMs = now)
        val record = UnlockToldRecord.read(app)
        assertNotNull(record)
        assertEquals("the boot that posted it", boot, record!!.bootWallMs)
        assertEquals("about the older restart", olderBoot, record.aboutBootWallMs)
        assertTrue(text().orEmpty().contains(earlierMarker))
        assertTrue("not worded as this restart", text() != toldText(1))
    }

    @Test fun `an earlier notice is not said again while recording is switched off, and is kept for later`() {
        logOf(firstCall)
        run()
        AppPreferences(app).apply { setAutoRecordIncomingEnabled(false); setAutoRecordOutgoingEnabled(false) }
        restart()
        assertTrue("nothing said while recording is off: ${texts()}", posted().isEmpty())
        assertNotNull("kept, not lost", UnlockToldRecord.read(app))
    }

    @Test fun `a swiped notice is not said again at the next restart`() {
        logOf(firstCall)
        run()
        runBlocking { MissedNoticeSeen.forgetFrom(app, shadowOf(posted().single().deleteIntent).savedIntent) }
        assertNull(UnlockToldRecord.read(app))
        assertTrue(log(), has(SafeLine.of(WdLines.BG_NOTICE_GONE)))
        restart()
        assertTrue(posted().isEmpty())
    }

    @Test fun `an opened notice is not said again at the next restart`() {
        logOf(firstCall)
        run()
        runBlocking { MissedNoticeSeen.forgetFrom(app, shadowOf(posted().single().contentIntent).savedIntent) }
        assertNull(UnlockToldRecord.read(app))
        restart()
        assertTrue(posted().isEmpty())
    }

    @Test fun `the swipe of an earlier boot's notice does not clear the record of a newer one`() {
        logOf(firstCall)
        run()
        val oldSwipe = shadowOf(posted().single().deleteIntent).savedIntent
        restart(LogCall(secondBoot + 10_000, number = "+14155550103"))
        runBlocking { MissedNoticeSeen.forgetFrom(app, oldSwipe) }
        assertNotNull(UnlockToldRecord.read(app))
    }

    @Test fun `a notice still on screen is kept for a restart, whatever a later retry pass finds`() {
        logOf(firstCall)
        run()
        retry(atWallMs = now + 1_000L)
        assertNotNull(UnlockToldRecord.read(app))
        assertEquals(1, posted().size)
    }

    @Test fun `the calls are marked as seen only with their record on disk`() {
        logOf(firstCall)
        run()
        assertEquals(1, UnlockToldRecord.read(app)?.total)
        assertEquals(listOf(endOf(firstCall)), observed())
    }
}
