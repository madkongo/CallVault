/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.utils.safelog.SafeLine
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G16 §2.1 T2 (N2-028, L1, L8): what each kind gets, the route last, failures isolated, one always-on line with no raw name. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SavedCallStepsTableTest {

    class RecordingSteps(private val failing: Set<String> = emptySet(), private val cancelAt: String? = null) : SavedCallSteps.Steps {
        val calls = ArrayList<String>()
        val lines = ArrayList<String>()
        private fun call(name: String) {
            calls += name
            if (name == cancelAt) throw CancellationException("cancelled")
            if (name in failing) throw IllegalStateException("boom")
        }
        override fun routeSidecar(name: String) = call("sidecar")
        override fun transcribe(name: String) = call("transcribe")
        override fun waveform(name: String, uri: Uri) = call("waveform")
        override suspend fun storeLength(name: String, uri: Uri) = call("length")
        override fun recordHealth(saved: SavedCallSteps.Saved) = call("health")
        override fun route(uri: Uri, name: String, mimeType: String) = call("route")
        override fun ask(name: String) = call("ask")
        override fun record(line: SafeLine) { lines += line.render() }
    }

    private val name = "20260928_143000.123+0300_in_secret-contact.ogg"

    private fun saved(kind: SavedCallSteps.Kind, held: Boolean = false) = SavedCallSteps.Saved(
        name, Uri.parse("content://x/1"), "audio/ogg", 100L, 1L, kind, held,
        if (kind == SavedCallSteps.Kind.FINISHED) null else SavedCallSteps.CutFacts(cutAt = 2L),
    )

    private fun run(s: SavedCallSteps.Saved, steps: RecordingSteps) = runBlocking { SavedCallSteps.afterSaved(s, steps) }

    @Test
    fun `FINISHED not held - details file, transcription, waveform, length (BabApps #530), route last`() {
        val steps = RecordingSteps()
        run(saved(SavedCallSteps.Kind.FINISHED), steps)
        assertEquals(listOf("sidecar", "transcribe", "waveform", "length", "route"), steps.calls)
    }

    @Test
    fun `FINISHED held - waveform only, the question asked last`() {
        val steps = RecordingSteps()
        run(saved(SavedCallSteps.Kind.FINISHED, held = true), steps)
        assertEquals(listOf("waveform", "length", "ask"), steps.calls)
    }

    @Test
    fun `CUT_OFF - every step, the waveform and the route new, the route last, never a question`() {
        val steps = RecordingSteps()
        run(saved(SavedCallSteps.Kind.CUT_OFF), steps)
        assertEquals(listOf("sidecar", "transcribe", "waveform", "length", "health", "route"), steps.calls)
    }

    @Test
    fun `REPAIRED - as a cut-off`() {
        val steps = RecordingSteps()
        run(saved(SavedCallSteps.Kind.REPAIRED), steps)
        assertEquals(listOf("sidecar", "transcribe", "waveform", "length", "health", "route"), steps.calls)
    }

    @Test
    fun `held with a kind other than FINISHED is logged and run as not held`() {
        val steps = RecordingSteps()
        run(saved(SavedCallSteps.Kind.CUT_OFF, held = true), steps)
        assertFalse(steps.calls.contains("ask"))
        assertTrue(steps.calls.contains("route"))
        assertTrue(steps.lines.contains("saved-steps: held ignored for kind=CUT_OFF"))
    }

    @Test
    fun `one step throwing does not stop the others`() {
        val steps = RecordingSteps(failing = setOf("transcribe", "waveform"))
        val report = run(saved(SavedCallSteps.Kind.CUT_OFF), steps)
        assertEquals(listOf("sidecar", "transcribe", "waveform", "length", "health", "route"), steps.calls)
        assertEquals("FAILED(IllegalStateException)", report.results["waveform"])
        assertEquals("ok", report.results["route"])
    }

    @Test
    fun `cancellation is rethrown`() {
        val steps = RecordingSteps(cancelAt = "transcribe")
        val thrown = runCatching { run(saved(SavedCallSteps.Kind.FINISHED), steps) }.exceptionOrNull()
        assertTrue(thrown is CancellationException)
        assertFalse("nothing after a cancel", steps.calls.contains("route"))
    }

    @Test
    fun `one always-on line with the safe name only`() {
        val steps = RecordingSteps(failing = setOf("route"))
        run(saved(SavedCallSteps.Kind.CUT_OFF), steps)
        val line = steps.lines.single { it.startsWith("saved-steps:") }
        assertFalse("no raw name", line.contains("secret-contact"))
        assertTrue(line, line.contains("kind=CUT_OFF held=false sidecar=ok transcribe=ok waveform=ok length=ok health=ok route=FAILED(IllegalStateException)"))
    }
}
