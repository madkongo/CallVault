/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** N2-019 r2 MEDIUM-3: every failure line carries its cause (the failure class and our first frame, or the denied permission); a failed mark writes a line. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BootUnlockCauseTest : BootUnlockRunBase() {

    @Test fun `a provider that throws says the failure class with the reason`() {
        logOf { throw IllegalStateException("provider died") }
        run()
        assertTrue(log(), log().contains("could not be counted (CALL_LOG_FAILED: IllegalStateException"))
    }

    @Test fun `a provider that refuses the read names the permission, with the failure class`() {
        logOf { throw SecurityException("READ_CALL_LOG revoked") }
        run()
        assertTrue(log(), log().contains("could not be counted (NO_CALL_LOG_PERMISSION: SecurityException"))
    }

    @Test fun `a failure that arrives after nothing timed out is not called a timeout`() {
        logOf { throw android.database.sqlite.SQLiteException("disk I/O error") }
        run()
        assertTrue(log(), log().contains("CALL_LOG_FAILED: SQLiteException"))
        assertTrue(log(), !log().contains("CALL_LOG_TIMED_OUT"))
    }

    @Test fun `marks that fail write one line with how many and why`() {
        val ends = listOf(1_000L, 2_000L, 3_000L)
        BootUnlockGap.markSeen(app, ends) { if (it == 2_000L) throw java.io.IOException("disk full") }
        assertTrue(log(), log().contains("1 of 3 calls could not be marked as seen (IOException"))
    }

    @Test fun `marks that all work write no failure line`() {
        BootUnlockGap.markSeen(app, listOf(1_000L, 2_000L)) { }
        assertTrue(log(), !log().contains("could not be marked as seen"))
    }

    @Test fun `a hold released at the deadline says the count was still running`() {
        BootUnlockGap.sayHoldReleased(app)
        assertTrue(log(), has(SafeLine.of(WdLines.BG_HOLD_RELEASED)))
    }
}
