/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 C `ResumeSpeedTest` (M8): a resumed run does not call `recordSpeed` (RED): it would divide the time of the passes
 * that ran by the whole audio length. Through the real runner and Room; the engine's report of a resume is the token's
 * `resumedPasses`, which [TranscriptionEngine] sets from [PassResume].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ResumeSpeedTest {

    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val model = "small-q5_1"
    /** The learned speed lives in the shared prefs file; only its entries are cleared, so nothing else is touched. */
    private fun clearSpeed() {
        val p = context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)
        val edit = p.edit()
        p.all.keys.filter { it.contains(model) }.forEach(edit::remove)
        edit.commit()
    }

    @Before
    fun setUp() = runBlocking {
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE) }
        clearSpeed()
    }

    @After
    fun tearDown() {
        clearSpeed()
        EngineRuns.clearForTest()
    }

    private suspend fun run(name: String, resumed: Int) {
        RecordingCatalog.recordLocal(context, name, "content://local/$name".toUri(), 10L, 100L, RecordingOrigin.RECORDED)
        TranscriptionRunner(context, audioDurationMs = { 20 * 60_000L }, onFinished = { _, _ -> }) { _, _, _, _, _, _, _ ->
            RunToken.required().resumedPasses = resumed
            listOf(TranscriptSegment(0, 1000, "שלום"))
        }.runBatch(model, "/models/small.bin", "he", listOf(name))
    }

    @Test
    fun `a resumed run learns no speed and says so`() = runBlocking {
        run("resumed.ogg", resumed = 2)

        assertNull("a resumed run's speed was learned", AppPreferences(context).getTranscriptionRtf(model))
        assertTrue(UsbDebuggingEvents.readForReport(context).orEmpty().contains("speed not learned: resumed run"))
    }

    @Test
    fun `an uninterrupted run still learns it`() = runBlocking {
        run("whole.ogg", resumed = 0)

        assertNotNull(AppPreferences(context).getTranscriptionRtf(model))
    }
}
