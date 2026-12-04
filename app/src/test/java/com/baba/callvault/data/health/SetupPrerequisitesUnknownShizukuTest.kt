/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.server.ShizukuStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #505 r2 H1: a Shizuku that does not answer is UNKNOWN. It is never a reason a call "was not recorded", and never "not running". */
class SetupPrerequisitesUnknownShizukuTest {

    private fun missing(status: ShizukuStatus, connected: Boolean = false) = SetupPrerequisites.firstMissing(
        mode = PrivilegedMode.SHIZUKU, hasFolder = true, isPaired = true, devOptionsDisabled = false, hasSecureSettings = true,
        daemonConnected = connected, shizuku = status,
    )

    @Test fun `a Shizuku that does not answer never makes a call count as unrecorded`() {
        assertFalse(SetupPrerequisites.leavesCallUnrecorded(missing(ShizukuStatus.NOT_ANSWERING)))
    }

    @Test fun `a Shizuku that is known to be stopped still does`() {
        assertTrue(SetupPrerequisites.leavesCallUnrecorded(missing(ShizukuStatus.NOT_RUNNING)))
    }

    @Test fun `an unknown Shizuku is not the stopped one (Home must word them differently)`() {
        assertTrue(missing(ShizukuStatus.NOT_ANSWERING) != missing(ShizukuStatus.NOT_RUNNING))
    }

    @Test fun `a connected recorder outranks an unknown Shizuku`() {
        assertTrue(missing(ShizukuStatus.NOT_ANSWERING, connected = true) == null)
    }
}
