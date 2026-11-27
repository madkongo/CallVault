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
import com.baba.callvault.server.DebugFaults
import com.baba.callvault.transcription.PassCheckpoint
import com.baba.callvault.transcription.TranscriptSegment
import com.baba.callvault.transcription.cloud.CloudUploadKit.FakeAudio
import com.baba.callvault.transcription.cloud.CloudUploadKit.FakeService
import com.baba.callvault.transcription.cloud.CloudUploadKit.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 C `CloudResumeTest`: pass 3 fails past `PassRetry` → retry → posts start at pass 3 (RED), and the G10-E carry L5:
 * a resumed run sends no whole upload, no first container pass and no WAV probe again, and its seams join as an
 * uninterrupted run's. Through the real [CloudUploadRun], the real client and real checkpoint files; pass 3 fails through
 * the run E6 hook (`tx_pass_fail_after`), unsent, as a passing failure after PassRetry's tries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CloudResumeTest {

    @get:Rule val tmp = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = context.getSharedPreferences("test_cloud_resume", Context.MODE_PRIVATE)
    private val groq = CloudEndpoint.resolve(TranscriptionService.GROQ, null, null)!!
    private val refusals = ContainerRefusals(prefs) { 100L * 24 * 60 * 60 * 1000 }
    private val ogg = Request("chunk.ogg", "audio/ogg")
    private val whole = Request("audio.ogg", "audio/ogg")
    private var token = 0L

    @Before
    fun setUp() { PassCheckpoint.root(context).deleteRecursively() }

    @After
    fun reset() {
        prefs.edit().clear().commit()
        WavProbeVerdicts.resetForTest()
        DebugFaults.readForTest = null
        PassCheckpoint.root(context).deleteRecursively()
    }

    private fun recording(minutes: Int, declared: Boolean = true) =
        FakeAudio(tmp.newFolder(), durationMs = minutes * 60_000L, sizeBytes = minutes * 180_000L, declared = declared)

    private fun store(name: String = "call.ogg") = (++token).let { id ->
        CloudPassStore { mode -> PassCheckpoint.open(context, name, "base|mode=$mode", id) }
    }

    private fun run(audio: CloudAudio, service: FakeService, store: CloudPassStore?): List<TranscriptSegment> =
        CloudUploadRun(groq, CloudTranscriptionClient(service), "k", "he", audio, refusals, { false }, { }, { }, checkpoints = store).run()

    private fun failsAt(oneBasedPass: Int, block: () -> Unit) {
        DebugFaults.readForTest = { "tx_pass_fail_after=${oneBasedPass - 1}" }
        try {
            block()
            fail("expected a passing failure")
        } catch (e: CloudError) {
            assertEquals(CloudError.Kind.RETRY_LATER, e.kind)
        } finally {
            DebugFaults.readForTest = null
        }
    }

    @Test
    fun `pass 3 fails past PassRetry, and the retry posts from pass 3 only`() {
        val first = FakeService { _, _ -> CloudUploadKit.ok() }
        failsAt(3) { run(recording(20), first, store()) }
        assertEquals("passes 1 and 2 were sent", listOf(ogg, ogg), first.requests)

        val retryAudio = recording(20)
        val retry = FakeService { _, _ -> CloudUploadKit.ok() }
        val resumed = run(retryAudio, retry, store())

        assertEquals(listOf("remux 3", "remux 4"), retryAudio.calls)
        assertEquals(listOf(ogg, ogg), retry.requests)
        val uninterrupted = run(recording(20), FakeService { _, _ -> CloudUploadKit.ok() }, null)
        assertEquals("the seams join as an uninterrupted run's", uninterrupted, resumed)
    }

    @Test
    fun `a resumed run sends no whole upload and no first container pass again (L5)`() {
        // An 8-minute call: the whole upload is refused without a reason, container pass 1 goes, pass 2 fails.
        val first = FakeService { n, _ -> if (n == 0) HttpReply(400, "") else CloudUploadKit.ok() }
        failsAt(2) { run(recording(8), first, store()) }
        assertEquals(listOf(whole, ogg), first.requests)

        val retryAudio = recording(8)
        val retry = FakeService { _, _ -> CloudUploadKit.ok() }
        run(retryAudio, retry, store())

        assertEquals(listOf("remux 2"), retryAudio.calls)
        assertEquals(listOf(ogg), retry.requests)
    }

    @Test
    fun `an unknown-length call resumes at its next container piece`() {
        val first = FakeService { _, _ -> CloudUploadKit.ok() }
        failsAt(3) { run(recording(14, declared = false), first, store()) }
        assertEquals(2, first.requests.size)

        val retry = FakeService { _, _ -> CloudUploadKit.ok() }
        run(recording(14, declared = false), retry, store())
        assertEquals("only the third piece", 1, retry.requests.size)
    }

    @Test
    fun `another recording's checkpoint is never used`() {
        failsAt(3) { run(recording(20), FakeService { _, _ -> CloudUploadKit.ok() }, store("a.ogg")) }

        val audio = recording(20)
        run(audio, FakeService { _, _ -> CloudUploadKit.ok() }, store("b.ogg"))
        assertEquals(listOf("remux 1", "remux 2", "remux 3", "remux 4"), audio.calls)
    }
}
