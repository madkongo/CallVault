/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** r2 (general L2): with two switch screens composed at once, only one shows the switch dialog; the other takes over when it leaves. */
class ModeSwitchDialogOwnerTest {

    @Test
    fun `the latest screen to appear shows the dialog, and the other takes over when it leaves`() {
        val owner = ModeSwitchDialogOwner()
        val settings = Any()
        val permissions = Any()

        owner.claim(settings)
        owner.claim(permissions)
        assertTrue(owner.owns(permissions))
        assertFalse(owner.owns(settings))

        owner.release(permissions)
        assertTrue(owner.owns(settings))
        owner.release(settings)
        assertFalse(owner.owns(settings))
    }
}
