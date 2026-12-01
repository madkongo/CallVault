/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** N2-019 / #112 (G04-E r1 findings 5 and 10): after the unlock the always-on log says what the locked-boot step did, or that it did not run. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BootUnlockOutcomeTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val wall = 1_700_000_000_000L

    @After fun tearDown() { LockedBootMirror.write(app, false) }

    private fun log() = UsbDebuggingEvents.readForReport(app).orEmpty()

    @Test fun `a posted notice is said as posted`() {
        LockedBootMirror.noteOutcome(app, LockedBootMirror.Outcome.POSTED)
        BootUnlockGap.sayLockedBootOutcome(app, lockedWallMs = wall, bootWallMs = wall + 1_000)
        assertTrue(log(), log().contains(SafeLine.of(WdLines.BG_NOTICE_POSTED).render()))
    }

    @Test fun `a notice that was not posted says why, with the typed outcome`() {
        LockedBootMirror.noteOutcome(app, LockedBootMirror.Outcome.FAILED_SECURITY)
        BootUnlockGap.sayLockedBootOutcome(app, lockedWallMs = wall, bootWallMs = wall)
        assertTrue(log(), log().contains(SafeLine.of(WdLines.BG_NOTICE_NOT_POSTED, Arg.code(LockedBootMirror.Outcome.FAILED_SECURITY)).render()))
    }

    @Test fun `a locked-boot step that never ran, or an outcome of another boot, is said as not run, never as posted`() {
        LockedBootMirror.noteOutcome(app, LockedBootMirror.Outcome.POSTED)
        BootUnlockGap.sayLockedBootOutcome(app, lockedWallMs = wall, bootWallMs = wall + BootUnlockGap.CLOCK_TOLERANCE_MS + 1)
        assertFalse(log(), log().contains(SafeLine.of(WdLines.BG_NOTICE_POSTED).render()))
        assertTrue(log(), log().contains(SafeLine.of(WdLines.BG_NOTICE_NOT_POSTED, Arg.code(LockedBootMirror.Outcome.NOT_RUN)).render()))
    }

    @Test fun `no missed calls has its own line, not a skipped locked-boot notice`() {
        val none = SafeLine.of(WdLines.BG_NONE_MISSED).render()
        assertFalse("the line must not read as the locked-boot notice being skipped", none.contains("before the first unlock"))
        assertFalse(BootUnlockGap.Skip.entries.any { it.name == "NONE_MISSED" })
    }
}
