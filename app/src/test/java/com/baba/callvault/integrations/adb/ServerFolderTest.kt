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
import com.baba.callvault.integrations.scrcpy.ServerFolder
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** BabApps #484 SJ1 round 2: the server file is named by its folder, never by a path. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ServerFolderTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `the server folder is one of our two folders or other`() {
        assertEquals(ServerFolder.FILES, ServerFolder.of(File(app.getExternalFilesDir(null), "scrcpy-x-server.jar"), app))
        assertEquals(ServerFolder.CACHE, ServerFolder.of(File(app.externalCacheDir, "scrcpy-x-server.jar"), app))
        assertEquals(ServerFolder.OTHER, ServerFolder.of(File("/sdcard/Dana/scrcpy-x-server.jar"), app))
    }
}
