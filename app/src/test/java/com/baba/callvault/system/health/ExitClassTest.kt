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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #447 (#289, N2-099): a USER_REQUESTED exit is classed by the reason Android wrote (design W3-G17 §4.2).
 * Android 11-13 records the package manager's kill during an update as "stop <pkg> due to installPackageLI", which is
 * not the user's stop; a second update within 3 days must not be announced as "you stopped CallVault".
 */
class ExitClassTest {

    private val pkg = "com.baba.callvault"

    private fun userRequested(description: String?) = ExitRecord(1_000L, ApplicationExitInfo.REASON_USER_REQUESTED, description)

    private fun assertClass(expected: ExitClass, description: String?) =
        assertEquals("\"$description\"", expected, AppStopHistory.classify(userRequested(description)))

    @Test
    fun `no description is NO_TEXT and not a user stop`() {
        assertClass(ExitClass.NO_TEXT, null)
        assertFalse(AppStopHistory.isUserStop(userRequested(null)))
    }

    @Test
    fun `a text without stop, such as a swipe, is CLOSED and not a user stop`() {
        assertClass(ExitClass.CLOSED, "remove task")
        assertFalse(AppStopHistory.isUserStop(userRequested("remove task")))
    }

    @Test
    fun `Active apps Stop is a user stop, with and without the bracket tag`() {
        listOf("fully stop $pkg/0 by user request", "[STOP APP] fully stop $pkg/0 by user request").forEach {
            assertClass(ExitClass.USER_STOP, it)
            assertTrue(it, AppStopHistory.isUserStop(userRequested(it)))
        }
    }

    @Test
    fun `Force stop from a pid is a user stop, with and without the bracket tag`() {
        listOf("stop $pkg due to from pid 1234", "[FORCE STOP] stop $pkg due to from pid 3887").forEach {
            assertClass(ExitClass.USER_STOP, it)
            assertTrue(it, AppStopHistory.isUserStop(userRequested(it)))
        }
    }

    @Test
    fun `the installer's kill during an update is APP_UPDATE and not a user stop`() {
        listOf("stop $pkg due to installPackageLI", "[FORCE STOP] stop $pkg due to installPackageLI").forEach {
            assertClass(ExitClass.APP_UPDATE, it)
            assertFalse(it, AppStopHistory.isUserStop(userRequested(it)))
        }
    }

    @Test
    fun `each package-manager kill is PACKAGE_CHANGE and not a user stop`() {
        listOf(
            "setEnabledSetting", "movePackageInternal", "clearApplicationProfileData", "loadPrivatePackagesInner", "deletePackageX",
            "hiding pkg", "hiding pkg 10123",
        ).map { "stop $pkg due to $it" }.forEach {
            assertClass(ExitClass.PACKAGE_CHANGE, it)
            assertFalse(it, AppStopHistory.isUserStop(userRequested(it)))
        }
    }

    @Test
    fun `an unknown text with stop is UNKNOWN_STOP and still a user stop`() {
        listOf("stop $pkg due to oem cleaner", "stop $pkg due to clear data", "[FORCE STOP] something new", "kill and stop by vendor").forEach {
            assertClass(ExitClass.UNKNOWN_STOP, it)
            assertTrue(it, AppStopHistory.isUserStop(userRequested(it)))
        }
    }

    @Test
    fun `an exact match is required for the update reason`() {
        assertClass(ExitClass.UNKNOWN_STOP, "stop $pkg due to installPackageLIX")
    }

    @Test
    fun `a different exit reason has no class and is never a user stop`() {
        val lowMemory = ExitRecord(1_000L, ApplicationExitInfo.REASON_LOW_MEMORY, "stop $pkg due to from pid 1")
        assertNull(AppStopHistory.classify(lowMemory))
        assertFalse(AppStopHistory.isUserStop(lowMemory))
    }

    @Test
    fun `the newest user stop skips a newer update kill`() {
        val forceStop = ExitRecord(1_000L, ApplicationExitInfo.REASON_USER_REQUESTED, "stop $pkg due to from pid 99")
        val update = ExitRecord(2_000L, ApplicationExitInfo.REASON_USER_REQUESTED, "stop $pkg due to installPackageLI")
        assertEquals(forceStop, AppStopHistory.latestUserStop(listOf(update, forceStop)))
    }

    // The skeleton (DESIGN-CHECKLIST Q27): known words kept, our package and every number replaced, at most 60 chars.

    @Test
    fun `the skeleton keeps the reason with the package and numbers replaced`() {
        assertEquals("oem cleaner <n> for <pkg>", AppStopHistory.stopReasonSkeleton("stop $pkg due to oem cleaner 4711 for $pkg", pkg))
    }

    @Test
    fun `a text without a reason gives the whole text as the skeleton, tag removed`() {
        assertEquals("killed <n> stop <pkg>/<n>", AppStopHistory.stopReasonSkeleton("[VENDOR] killed 12 stop $pkg/0", pkg))
    }

    @Test
    fun `the skeleton is cut at 60 characters`() {
        val skeleton = AppStopHistory.stopReasonSkeleton("stop $pkg due to " + "x".repeat(200), pkg)
        assertEquals(60, skeleton.length)
    }

    // Round 2 (rv-g17b-r1 L1 + Kotlin LOWs): tags without a space, tagged package-manager kills, case.

    @Test
    fun `a tag with no space after it is still removed`() {
        assertClass(ExitClass.USER_STOP, "[STOP APP]fully stop $pkg/0 by user request")
        assertClass(ExitClass.APP_UPDATE, "[FORCE STOP]stop $pkg due to installPackageLI")
    }

    @Test
    fun `a tagged package-manager kill is PACKAGE_CHANGE`() {
        assertClass(ExitClass.PACKAGE_CHANGE, "[FORCE STOP] stop $pkg due to hiding pkg")
        assertClass(ExitClass.PACKAGE_CHANGE, "[FORCE STOP] stop $pkg due to setEnabledSetting")
    }

    @Test
    fun `the user-stop forms and due to match in any case, the update reason only exactly`() {
        assertClass(ExitClass.USER_STOP, "Fully Stop $pkg/0 By User Request")
        assertClass(ExitClass.USER_STOP, "Stop $pkg Due To From Pid 12")
        assertClass(ExitClass.APP_UPDATE, "Stop $pkg DUE TO installPackageLI")
        assertClass(ExitClass.UNKNOWN_STOP, "stop $pkg due to installpackageli")
    }
}
