/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * Review of the #143 + #407 merge: the join toggle marks 0, waits about a second, marks 1. The observer now reads through the
 * shell on its own thread and can report the OFF up to a few seconds after it happened, by which time the mark says 1: that
 * late OFF is still ours and must not be judged the user's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OwnWriteMarkRaceTest {

    @Before fun clean() {
        com.baba.callvault.integrations.adb.WdLedger.current().resetForNewBoot()
    }

    private fun advance(ms: Long) = ShadowSystemClock.advanceBy(Duration.ofMillis(ms))

    @Test
    fun `an off read late, after our on was marked, is still our own off`() {
        AdbShell.markOwnWirelessDebuggingWrite(0)
        advance(1_000)
        AdbShell.markOwnWirelessDebuggingWrite(1)
        advance(1_500) // the observer's shell read comes back

        assertTrue("the late OFF", AdbShell.didWeJustSetWirelessDebugging(enabled = false))
        assertTrue("and the ON", AdbShell.didWeJustSetWirelessDebugging(enabled = true))
    }

    @Test
    fun `the superseded off is forgotten after a short grace, so the user's own off is not taken for ours`() {
        AdbShell.markOwnWirelessDebuggingWrite(0)
        advance(1_000)
        AdbShell.markOwnWirelessDebuggingWrite(1)
        advance(5_000)

        assertFalse(AdbShell.didWeJustSetWirelessDebugging(enabled = false))
        assertTrue(AdbShell.didWeJustSetWirelessDebugging(enabled = true))
    }

    @Test
    fun `a mark expires on its own after the window`() {
        AdbShell.markOwnWirelessDebuggingWrite(1)
        advance(10_001)
        assertFalse(AdbShell.didWeJustSetWirelessDebugging(enabled = true))
    }

    @Test
    fun `taking a mark back removes it`() {
        AdbShell.markOwnWirelessDebuggingWrite(0)
        com.baba.callvault.integrations.adb.WdLedger.current().resetForNewBoot()
        assertFalse(AdbShell.didWeJustSetWirelessDebugging(enabled = false))
    }

    @Test
    fun `an off marked after an on supersedes it the same way`() {
        AdbShell.markOwnWirelessDebuggingWrite(1)
        advance(500)
        AdbShell.markOwnWirelessDebuggingWrite(0)
        advance(1_000)
        assertTrue(AdbShell.didWeJustSetWirelessDebugging(enabled = false))
        assertTrue("a late ON read after our off", AdbShell.didWeJustSetWirelessDebugging(enabled = true))
        advance(5_000)
        assertFalse(AdbShell.didWeJustSetWirelessDebugging(enabled = true))
    }
}
