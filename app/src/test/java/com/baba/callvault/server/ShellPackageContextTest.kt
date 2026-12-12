/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #486: the system-context delivery path acquires the provider as the shell package, which the activity manager accepts for uid 2000. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ShellPackageContextTest {
    @Test fun `the context says it is the shell package, in both names the framework reads`() {
        val ctx = ShellPackageContext(ApplicationProvider.getApplicationContext())
        assertEquals("com.android.shell", ctx.packageName)
        assertEquals("com.android.shell", ctx.opPackageName)
        // The activity thread reads the op package through the hidden method by name; it must be the same answer through the base type.
        assertEquals("com.android.shell", (ctx as android.content.Context).javaClass.getMethod("getOpPackageName").invoke(ctx))
    }
}
