/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.cloud

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.transcription.cloud.CloudUploadKit.FakeAudio
import com.baba.callvault.transcription.cloud.CloudUploadKit.FakeService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * G16 §5.2 (M7), "the fixer confirms with a test": cloud-transcription pass files stay in `cacheDir`. A pass file Android clears
 * before it is sent fails that pass with an I/O error, which is NOT a refusal by the service: no refusal mark is written, nothing
 * is sent empty, and the run's ordinary failure path (the worker's retry) takes it. Through the real [CloudUploadRun].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CloudPassVanishTest {

    @get:Rule val tmp = TemporaryFolder()

    private val prefs = ApplicationProvider.getApplicationContext<Context>()
        .getSharedPreferences("test_cloud_vanish", Context.MODE_PRIVATE)
    private val groq = CloudEndpoint.resolve(TranscriptionService.GROQ, null, null)!!
    private val refusals = ContainerRefusals(prefs) { 100L * 24 * 60 * 60 * 1000 }

    @After
    fun reset() {
        prefs.edit().clear().commit()
        WavProbeVerdicts.resetForTest()
    }

    @Test
    fun `a container piece cleared before it is sent fails the pass with an I-O error and marks nothing`() {
        // 12 minutes, length not declared: cut into container pieces on disk first, then sent in order.
        val audio = FakeAudio(tmp.newFolder(), durationMs = 12 * 60_000L, sizeBytes = 12 * 180_000L, declared = false)
        val service = FakeService { _, _ -> CloudUploadKit.ok() }
        val run = CloudUploadRun(
            groq, CloudTranscriptionClient(service), "k", "he", audio, refusals, { false }, { }, { },
            onPass = { index, _ -> if (index == 2) audio.pieces.forEach { it.file.delete() } },
        )

        val thrown = runCatching { run.run() }.exceptionOrNull()

        assertTrue("expected an I/O failure, got $thrown", thrown is IOException)
        assertFalse("a phone-side failure is never a refusal", thrown is CloudError)
        assertEquals("only the first piece was sent", 1, service.requests.size)
        assertTrue("no refusal mark", prefs.all.isEmpty())
    }
}
