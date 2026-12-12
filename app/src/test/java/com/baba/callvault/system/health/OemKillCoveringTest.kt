/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.app.ApplicationExitInfo
import com.baba.callvault.system.health.AppStopHistory.AppStart
import com.baba.callvault.system.health.AppStopHistory.ExitRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** BabApps #533 design 4: a missed call is blamed on the phone only when the phone's kill left the app down at the call. */
class OemKillCoveringTest {

    private val pkg = "com.baba.callvault"
    private val min = 60_000L
    private val hour = 60 * min
    private val callAt = 100 * hour

    private fun kill(at: Long, text: String = "iAwareR[SmartClean] -1ms(fg-service)") = ExitRecord(at, ApplicationExitInfo.REASON_OTHER, text, 1, pkg, 125)
    private fun start(at: Long) = AppStart(at, false)

    @Test
    fun `a phone kill with no start since is what covers the call`() {
        val k = kill(callAt - 3 * hour)
        assertEquals(k.atMillis, OemKillCovering.coveringKill(listOf(k), listOf(start(callAt - 10 * hour)), callAt, pkg)!!.atMillis)
    }

    @Test
    fun `a start after the kill, apart from the call's own wake, means the app was back`() {
        val k = kill(callAt - 3 * hour)
        assertNull(OemKillCovering.coveringKill(listOf(k), listOf(start(callAt - 2 * hour), start(callAt - 10 * hour)), callAt, pkg))
        val wake = start(callAt - 2 * min)
        assertEquals("the call's own wake is not a return", k.atMillis, OemKillCovering.coveringKill(listOf(k), listOf(wake), callAt, pkg)!!.atMillis)
    }

    @Test
    fun `no start history is unknown, never a claim`() {
        assertNull(OemKillCovering.coveringKill(listOf(kill(callAt - 3 * hour)), emptyList(), callAt, pkg))
    }

    @Test
    fun `a later exit of the main process means another stretch`() {
        val first = kill(callAt - 5 * hour)
        val second = ExitRecord(callAt - 4 * hour, ApplicationExitInfo.REASON_CRASH, "crash", 2, pkg, 100)
        assertNull(OemKillCovering.coveringKill(listOf(first, second), listOf(start(callAt - 10 * hour)), callAt, pkg))
    }

    @Test
    fun `a kill after the call does not cover it, and a user stop is not a phone kill`() {
        assertNull(OemKillCovering.coveringKill(listOf(kill(callAt + hour)), listOf(start(callAt - 10 * hour)), callAt, pkg))
        val user = ExitRecord(callAt - hour, ApplicationExitInfo.REASON_USER_REQUESTED, "[FORCE STOP] stop $pkg due to from pid 3 (com.android.settings)", 4, pkg, 100)
        assertNull(OemKillCovering.coveringKill(listOf(user), listOf(start(callAt - 10 * hour)), callAt, pkg))
    }
}
