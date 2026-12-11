/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.transcripts.export.TranscriptExportFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * G16 §5.2 (M7), "test that neither crashes": the update APK and the transcript share files stay in `cacheDir`. Cleared by Android,
 * the update is downloaded again (the install of a missing file is refused, not a crash) and a share exports again on the next tap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpdateAndShareVanishTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `a cleared update download is refused by the installer and the cache clean-ups do not throw`() {
        File(context.cacheDir, "updates").deleteRecursively()
        assertEquals(UpdateInstaller.SessionResult.FAILED, UpdateInstaller.installViaPackageInstaller(context, File(File(context.cacheDir, "updates"), "CallVault-9.9.9.apk")))
        UpdateManager.pruneStaleDownloads(context)
        UpdateManager.cleanupDownloadCache(context)
    }

    @Test
    fun `a transcript share file cleared by Android is written again on the next export`() {
        val first = TranscriptExportFile.write(context, "Call 1.txt", "text one")!!
        context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        val second = TranscriptExportFile.write(context, "Call 1.txt", "text two")!!
        assertTrue(second.exists())
        assertTrue(second.readText().contains("text two"))
        assertTrue(first.path == second.path || !first.exists())
    }
}
