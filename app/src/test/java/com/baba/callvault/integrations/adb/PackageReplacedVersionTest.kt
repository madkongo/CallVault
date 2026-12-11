/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.BuildConfig
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ArgText
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #484 SJ1 round 2: "Package replaced" carries our own version name. */
class PackageReplacedVersionTest {

    @Test
    fun `Package replaced carries our version name and the pending tag flags`() {
        val line = SafeLine.of(SetupLines.UPDATE_PACKAGE_REPLACED, Arg.appVersion(), Arg.flag(true), Arg.flag(false)).render()
        assertEquals("Package replaced; now ${BuildConfig.VERSION_NAME} (pending update tag set: true, names this version: false)", line)
        assertTrue(ArgText.isValidOutput(Arg.appVersion().kind, Arg.appVersion().render()))
    }
}
