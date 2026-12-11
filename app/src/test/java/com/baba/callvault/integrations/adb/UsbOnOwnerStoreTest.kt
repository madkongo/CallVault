/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #497 (design E2 §2): "ours" means CallVault's own automatic write turned USB debugging on, in THIS boot; a reboot reads as "not ours". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UsbOnOwnerStoreTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test
    fun aFreshStoreIsNotOurs() = assertFalse(UsbOnOwnerStore(context).isOurs(bootCount = 5))

    @Test
    fun ourWriteIsOursInThatBootAndAcrossInstances() {
        UsbOnOwnerStore(context).markOurs(bootCount = 5)
        assertTrue(UsbOnOwnerStore(context).isOurs(bootCount = 5))
    }

    @Test
    fun aRebootReadsAsNotOurs() {
        UsbOnOwnerStore(context).markOurs(bootCount = 5)
        assertFalse(UsbOnOwnerStore(context).isOurs(bootCount = 6))
    }

    @Test
    fun clearingMakesItTheUsers() {
        val s = UsbOnOwnerStore(context)
        s.markOurs(bootCount = 5)
        s.clear()
        assertFalse(UsbOnOwnerStore(context).isOurs(bootCount = 5))
    }

    @Test
    fun anUnreadableBootCountIsNeverOurs() {
        UsbOnOwnerStore(context).markOurs(bootCount = 5)
        assertFalse(UsbOnOwnerStore(context).isOurs(bootCount = -1))
    }
}
