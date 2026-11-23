/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps item 143 review N1/N2: recovery re-checks the marker under the lock, and a stale not-ours marker keeps the switch the user's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class JoinToggleRecoveryLockedTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val tenMinutesAgo get() = System.currentTimeMillis() - 10 * 60_000L

    @Before fun clean() {
        JoinToggleMarker(app).clear()
        JoinToggleMarker(app).releaseHold()
        AppPreferences(app).setWirelessDebuggingEnabledByUs(false)
    }

    @Test
    fun a_second_recovery_after_the_first_cleared_the_marker_changes_nothing() {
        assertTrue(JoinToggleMarker(app).begin(priorEnabledByUs = false, nowMs = tenMinutesAgo))
        assertNotNull(AdbShell.recoverInterruptedJoinToggleLocked(app, adbMode = true))
        // Something legitimate set the ownership after the first recovery; the second one must not touch it.
        AppPreferences(app).setWirelessDebuggingEnabledByUs(true)
        assertNull(AdbShell.recoverInterruptedJoinToggleLocked(app, adbMode = true))
        assertTrue(AppPreferences(app).wasWirelessDebuggingEnabledByUs())
    }

    @Test
    fun a_stale_marker_whose_prior_was_not_ours_keeps_the_switch_the_users_until_it_next_changes() {
        JoinToggleMarker(app).begin(priorEnabledByUs = false, nowMs = tenMinutesAgo)
        AdbShell.recoverInterruptedJoinToggleLocked(app, adbMode = true)
        assertFalse(JoinToggleMarker(app).isPending())
        assertTrue("held as the user's", JoinToggleMarker(app).treatsSwitchAsUsers())
        // The hold is durable: a new instance (a restarted process) still sees it.
        assertTrue(JoinToggleMarker(app).treatsSwitchAsUsers())
        JoinToggleMarker(app).releaseHold() // the switch observer saw a real change
        assertFalse(JoinToggleMarker(app).treatsSwitchAsUsers())
    }

    @Test
    fun a_stale_marker_whose_prior_was_ours_holds_nothing() {
        JoinToggleMarker(app).begin(priorEnabledByUs = true, nowMs = tenMinutesAgo)
        AdbShell.recoverInterruptedJoinToggleLocked(app, adbMode = true)
        assertFalse(JoinToggleMarker(app).treatsSwitchAsUsers())
        assertTrue(AppPreferences(app).wasWirelessDebuggingEnabledByUs())
    }
}
