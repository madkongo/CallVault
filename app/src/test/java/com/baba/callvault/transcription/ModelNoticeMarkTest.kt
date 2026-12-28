/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.Manifest
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import com.baba.callvault.testing.RefusingCommitPrefs
import com.baba.callvault.transcription.model.ModelRepository
import com.baba.callvault.transcription.model.TranscriptionModel
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * BabApps #576 r6 (design L4, §6 T24): the missing-model notice's told mark. A clear that storage refused is told, and the next missing
 * model is still told in this process; the app start with a model present clears a told mark that such a clear left on disk.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModelNoticeMarkTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val stored get() = context.getSharedPreferences(ModelWaitingNotice.FILE, Context.MODE_PRIVATE)
    private val model = TranscriptionModel.SMALL_Q5_1
    private val modelFile get() = File(ModelRepository.modelsDir(context), model.fileName)

    @Before
    fun setUp() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        TranscriptionKick.requester = { _, _, _ -> }
        workManagerRule.start(IsolatedWorkManagerRule.synchronousConfiguration())
        stored.edit().clear().commit()
    }

    @After
    fun tearDown() {
        modelFile.delete()
        ModelWaitingNotice.resetForTest()
        TranscriptionKick.uninstallForTest()
        stored.edit().clear().commit()
    }

    private fun log() = UsbDebuggingEvents.readForReport(context).orEmpty()

    @Test
    fun `T24 a clear that storage refused is told, and the next missing model is still told`() {
        stored.edit().putBoolean("told", true).commit()
        val real = stored
        ModelWaitingNotice.prefsFor = { RefusingCommitPrefs(real) }

        ModelWaitingNotice.clear(context)

        assertTrue(log(), log().contains("model notice mark not kept"))
        assertTrue("the stale told mark silenced the next missing model", ModelWaitingNotice.tellOnce(context))
    }

    @Test
    fun `T24b the app start with a model present clears a told mark that a refused clear left`() = runBlocking {
        stored.edit().putBoolean("told", true).commit()
        modelFile.parentFile?.mkdirs()
        RandomAccessFile(modelFile, "rw").use { it.setLength(model.sizeBytes) }

        TranscriptionAppStart.run(context)

        assertFalse("the stale told mark is still there", stored.getBoolean("told", false))
    }
}
