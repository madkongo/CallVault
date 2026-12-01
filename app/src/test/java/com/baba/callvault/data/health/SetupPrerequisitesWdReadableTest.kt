/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.adb.WdState
import com.baba.callvault.server.ShizukuStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G08-D (W3-G08 §5.2, R6): "the permission is missing and the recorder cannot be restarted" is a claim about Wireless debugging. Where the app's
 * read of it may be hidden (Android 17 QPR3) and nothing could say, no claim is made; Home then reaches the recorder-down status instead.
 */
class SetupPrerequisitesWdReadableTest {

    private fun missing(wdReadable: Boolean, canRelaunch: Boolean = false, mode: PrivilegedMode = PrivilegedMode.STANDALONE) =
        SetupPrerequisites.firstMissing(
            mode = mode, hasFolder = true, isPaired = true, devOptionsDisabled = false, hasSecureSettings = false,
            daemonConnected = false, shizuku = ShizukuStatus.READY, canRelaunchWithoutGrant = canRelaunch, wdReadable = wdReadable,
        )

    @Test fun `a proven-off switch with no grant is claimed`() {
        assertEquals(Prerequisite.SECURE_SETTINGS_GRANT, missing(wdReadable = true))
    }

    @Test fun `a switch nobody could read is not claimed`() {
        assertNull(missing(wdReadable = false))
    }

    @Test fun `a way back without the grant is never a claim`() {
        assertNull(missing(wdReadable = true, canRelaunch = true))
    }

    @Test fun `the other prerequisites do not wait for the switch`() {
        val noFolder = SetupPrerequisites.firstMissing(
            mode = PrivilegedMode.STANDALONE, hasFolder = false, isPaired = true, devOptionsDisabled = false, hasSecureSettings = false,
            daemonConnected = false, shizuku = ShizukuStatus.READY, wdReadable = false,
        )
        assertEquals(Prerequisite.RECORDING_FOLDER, noFolder)
    }

    @Test fun `only an on or off reading is readable`() {
        assertTrue(SetupPrerequisites.wdReadable(WdState.ON))
        assertTrue(SetupPrerequisites.wdReadable(WdState.OFF))
        assertFalse(SetupPrerequisites.wdReadable(WdState.UNKNOWN))
        assertFalse(SetupPrerequisites.wdReadable(WdState.NO_INFO))
    }
}
