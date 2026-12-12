/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.app.ApplicationExitInfo
import com.baba.callvault.system.health.AppStopHistory.ExitClass
import com.baba.callvault.system.health.AppStopHistory.ExitRecord
import com.baba.callvault.system.health.ExitEvents.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #533: the phone's own force stop is not "You stopped CallVault"; the user's Force stop still is. */
class AppStopHistoryOemTest {

    private val pkg = "com.baba.callvault"
    private fun stop(text: String?, at: Long = 1_000L) = ExitRecord(at, ApplicationExitInfo.REASON_USER_REQUESTED, text, 1, pkg, 125)

    private val powerGenie = "[FORCE STOP] stop $pkg due to from pid 2959 (system) iAwareR[PowerGenie abnormal cpu load] -1ms"

    @Test
    fun `the PowerGenie force stop is an oem stop and not a user stop`() {
        assertEquals(ExitClass.OEM_STOP, AppStopHistory.classify(stop(powerGenie)))
        assertFalse(AppStopHistory.isUserStop(stop(powerGenie)))
        assertNull("so no 'You stopped CallVault' notification is due", UserStopNotice.stopToNotify(listOf(stop(powerGenie)), 0L, 2_000L))
        assertNull(UserStopNotice.stopForCard(listOf(stop(powerGenie)), 0L, 2_000L))
    }

    @Test
    fun `vivo single-cleaner and xiaomi lock screen clean are oem stops too`() {
        assertEquals(ExitClass.OEM_STOP, AppStopHistory.classify(stop("[FORCE STOP] stop $pkg due to single-cleaner")))
        assertEquals(ExitClass.OEM_STOP, AppStopHistory.classify(stop("LockScreenClean")))
    }

    @Test
    fun `the user's own force stops stay user stops`() {
        for (text in listOf(
            "[FORCE STOP] stop $pkg due to from pid 3011 (com.android.settings)",
            "[FORCE STOP] stop $pkg due to from pid 3011 (com.android.settings) iAwareR[PowerGenie x] -1ms",
            "stop $pkg due to from pid 4242",
            "[STOP APP] fully stop $pkg/0 by user request",
        )) {
            assertTrue(text, AppStopHistory.isUserStop(stop(text)))
        }
    }

    @Test
    fun `a system stop with no phone tag is still treated as the user's`() {
        assertEquals(ExitClass.USER_STOP, AppStopHistory.classify(stop("[FORCE STOP] stop $pkg due to from pid 5 (system)")))
    }

    @Test
    fun `a system force stop tagged LowMem is the phone's too, as the recorder reads it (GP-M5)`() {
        val lowMem = "[FORCE STOP] stop $pkg due to from pid 2959 (system) iAwareR[LowMem] -1ms"
        assertEquals(ExitClass.OEM_STOP, AppStopHistory.classify(stop(lowMem)))
        assertFalse(AppStopHistory.isUserStop(stop(lowMem)))
    }

    @Test
    fun `a system stop with an unnamed iAware tag is the user's, so the app is not revived and not blamed on the phone (GP-M1)`() {
        val other = "[FORCE STOP] stop $pkg due to from pid 2959 (system) iAwareR[CloseHeavyApp] -1ms"
        assertTrue(AppStopHistory.isUserStop(stop(other)))
    }

    @Test
    fun `an oem stop is a background kill in the exit events, not a force stop`() {
        assertEquals(Kind.BACKGROUND_KILL, ExitEvents.kindOf(stop(powerGenie)))
        assertEquals(Kind.FORCE_STOP, ExitEvents.kindOf(stop("stop $pkg due to from pid 4242")))
    }
}
