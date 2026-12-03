/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import com.baba.callvault.R
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test fun `a restart before the notice was seen does not lose its calls - the next boot says it again, once`() {
        logOf(firstCall)
        run()
        assertEquals(toldText(1), text())
        restart()
        assertEquals("said again", toldText(1), text())
        assertTrue(log(), has(SafeLine.of(WdLines.BG_NOTICE_REPOSTED, Arg.count(1))))
        // A third boot does not say it a third time.
        restart(at = secondBoot + 10 * 24 * 3_600_000L)
        assertTrue("not a third time: ${posted().size}", posted().isEmpty())
        assertNull(UnlockToldRecord.read(app))
    }

    @Test fun `a restart with calls of its own carries the earlier ones into one notice`() {
        logOf(firstCall)
        run()
        restart(LogCall(secondBoot + 10_000, number = "+14155550103"))
        assertEquals("one earlier call and one of this boot", toldText(2), text())
    }

    @Test fun `a notice that was dismissed or opened is not said again after a restart`() {
        logOf(firstCall)
        run()
        manager.cancelAll()
        // The app's retry pass runs in this boot after the user swiped the notice away.
        retry(atWallMs = now + 1_000L)
        assertNull(UnlockToldRecord.read(app))
        assertTrue(log(), has(SafeLine.of(WdLines.BG_NOTICE_GONE)))
        restart()
        assertTrue(posted().isEmpty())
    }

    @Test fun `a notice still on screen is kept for a restart`() {
        logOf(firstCall)
        run()
        retry(atWallMs = now + 1_000L)
        assertNotNull(UnlockToldRecord.read(app))
        assertFalse(log(), has(SafeLine.of(WdLines.BG_NOTICE_GONE)))
        assertEquals(1, posted().size)
    }

    @Test fun `the calls are marked as seen only with their record on disk`() {
        logOf(firstCall)
        run()
        assertEquals(1, UnlockToldRecord.read(app)?.total)
        assertEquals(listOf(endOf(firstCall)), observed())
    }
}
