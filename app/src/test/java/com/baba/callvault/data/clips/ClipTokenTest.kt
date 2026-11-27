/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.clips

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.transcription.EngineRuns
import com.baba.callvault.transcription.FakeNativeAbort
import com.baba.callvault.transcription.HeavyModelPermit
import com.baba.callvault.transcription.Interrupt
import com.baba.callvault.transcription.RunEngine
import com.baba.callvault.transcription.RunKind
import com.baba.callvault.transcription.RunToken
import com.baba.callvault.transcription.Transcriber
import com.baba.callvault.transcription.TranscriptSegment
import com.baba.callvault.transcription.TranscriptionEngineChoice
import com.baba.callvault.transcription.YieldReason
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G10 §2.6 / §11 ClipTokenTest (H2): a clip runs under its own CLIP token and the permit. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClipTokenTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val clip = ClipCutter.Result(File("clip.ogg"), 0L, "audio/ogg")
    private val range = ClipRange(0L, 10_000L)
    private var calls = 0

    private fun onDevice(transcriber: Transcriber) {
        ClipTranscriber.chooseEngine = { _, _, _ -> TranscriptionEngineChoice.Run("small-q5_1", "/m", transcriber, isCloud = false, progressPercent = { 0 }) }
    }

    @Before fun setUp() { FakeNativeAbort.install() }

    @After
    fun tearDown() {
        EngineRuns.clearForTest()
        ClipTranscriber.chooseEngine = { c, p, m -> TranscriptionEngineChoice.choose(c, p, m, isNamedRun = true) }
    }

    @Test
    fun `a clip made after a Stop has lines`() = runBlocking {
        // An earlier run of the same recording was stopped; its token never reaches the clip's.
        RunToken(RunKind.TAP, "call.ogg", RunEngine.ON_DEVICE).apply { EngineRuns.register(this); interrupt(Interrupt.UserStop); EngineRuns.unregister(this) }
        onDevice { _, _, _, _, _, _, _ ->
            calls++
            check(HeavyModelPermit.isHeldBy(RunToken.required())) { "the clip decoded outside the permit" }
            listOf(TranscriptSegment(0, 1000, "hello"))
        }

        val outcome = ClipTranscriber.transcribe(context, clip, range, "call.ogg")

        assertTrue("$outcome", outcome is ClipTranscriber.Outcome.Done)
        assertEquals(1, (outcome as ClipTranscriber.Outcome.Done).lines.size)
    }

    @Test
    fun `a clip while the permit is held by anyone is Busy`() = runBlocking {
        onDevice { _, _, _, _, _, _, _ -> calls++; emptyList() }
        val inside = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.Default) {
            HeavyModelPermit.withPermit(RunToken(RunKind.SUMMARY, "x.ogg", RunEngine.LLAMA)) { inside.complete(Unit); release.await() }
        }
        inside.await()

        val outcome = ClipTranscriber.transcribe(context, clip, range, "call.ogg")

        release.complete(Unit); holder.join()
        assertEquals(ClipTranscriber.Outcome.Busy, outcome)
        assertEquals(0, calls)
    }

    @Test
    fun `leaving the screen stops the clip's own run at once`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var sawInterrupt = false
        onDevice { _, _, _, _, _, _, _ ->
            val t = RunToken.required()
            started.complete(Unit)
            val until = System.currentTimeMillis() + 3_000
            while (!t.isInterrupted && System.currentTimeMillis() < until) Thread.sleep(10)
            sawInterrupt = t.interrupt == Interrupt.UserStop
            emptyList()
        }
        val job = launch(Dispatchers.Default) { ClipTranscriber.transcribe(context, clip, range, "call.ogg") }
        started.await()

        job.cancel()
        job.join()

        assertTrue("a screen cancel did not stop the clip", sawInterrupt)
        assertTrue(!HeavyModelPermit.isHeld)
    }

    @Test
    fun `a cancel that lands before the watcher's first dispatch still stops the clip`() = runBlocking {
        // runBlocking is ONE thread: the watcher cannot be dispatched before the clip's decode starts, so a cancel that
        // lands at once reaches a watcher that never ran unless it was started undispatched.
        lateinit var job: kotlinx.coroutines.Job
        var sawInterrupt = false
        onDevice { _, _, _, _, _, _, _ ->
            val t = RunToken.required()
            job.cancel()
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                repeat(100) { if (!t.isInterrupted) kotlinx.coroutines.delay(10) }
            }
            sawInterrupt = t.interrupt == Interrupt.UserStop
            emptyList()
        }
        job = launch { ClipTranscriber.transcribe(context, clip, range, "call.ogg") }
        job.join()

        assertTrue("a cancel before the first dispatch did not stop the clip", sawInterrupt)
        assertTrue(!HeavyModelPermit.isHeld)
    }

    @Test
    fun `a clip whose engine throws never keeps the permit`() = runBlocking {
        onDevice { _, _, _, _, _, _, _ -> throw IllegalStateException("decoder died") }

        assertTrue(ClipTranscriber.transcribe(context, clip, range, "call.ogg") is ClipTranscriber.Outcome.Failed)
        assertTrue("the permit leaked", !HeavyModelPermit.isHeld)
        assertTrue(EngineRuns.snapshot().isEmpty())
    }

    @Test
    fun `a clip that yields for a call says so`() = runBlocking {
        onDevice { _, _, _, _, _, _, _ -> RunToken.required().interrupt(Interrupt.Yield(YieldReason.CALL)); emptyList() }

        assertEquals(ClipTranscriber.Outcome.Interrupted(YieldReason.CALL), ClipTranscriber.transcribe(context, clip, range, "call.ogg"))
    }

    @Test
    fun `a clip of a recording deleted mid-run fails, and only a delete of its own recording reaches it`() = runBlocking {
        onDevice { _, _, _, _, _, _, _ ->
            EngineRuns.interruptFor(listOf("other.ogg"), RunKind.ALL, Interrupt.Delete(Interrupt.Delete.Scope.RECORDING))
            EngineRuns.interruptFor(listOf("call.ogg"), RunKind.TRANSCRIPTION, Interrupt.UserStop)
            check(!RunToken.required().isInterrupted) { "a name-based transcription Stop reached the clip" }
            EngineRuns.interruptFor(listOf("call.ogg"), RunKind.ALL, Interrupt.Delete(Interrupt.Delete.Scope.RECORDING))
            listOf(TranscriptSegment(0, 1, "x"))
        }

        val outcome = ClipTranscriber.transcribe(context, clip, range, "call.ogg")

        assertTrue("$outcome", outcome is ClipTranscriber.Outcome.Failed)
        assertTrue(EngineRuns.snapshot().isEmpty())
    }
}
