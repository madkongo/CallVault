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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The debug A17_FORGET also forgets the shutdown record, or the next real boot logs about a shutdown that never happened. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForgetClearsShutdownRecordTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `forget removes the shutdown record`() {
        ShutdownWdRecord.save(app, ShutdownWdRecord(bootCount = 3, atMs = 1L, before = 1, decision = "test", after = null))
        assertNotNull(ShutdownWdRecord.load(app))
        AdbWriteBlockStoreForDebug.forget(app)
        assertNull(ShutdownWdRecord.load(app))
    }
}
