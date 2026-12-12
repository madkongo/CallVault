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
import com.baba.callvault.transcription.cloud.CloudUploadKit.FakeAudio
import com.baba.callvault.transcription.cloud.CloudUploadKit.FakeService
import com.baba.callvault.transcription.cloud.CloudUploadKit.Request
import com.baba.callvault.transcription.cloud.ContainerRefusals.Mark
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G10 §11 "Cloud (E)": `CloudTranscriberRefusalTest` (r2 H8: a bare 400 on container pass 1 → one WAV pass 1 → success
 * marks / 400 REJECTED with the message; a WAV pass over 20 MB is never sent; never more than one WAV probe per recording):
 *  - NONE on whole → container passes, no mark (RED: today it marks and sends WAV);
 *  - NONE on pass k → REJECTED, no mark;
 *  - `RECHECK_DUE`;
 *  - a clock moved back.
 *
 * Through the real decisions ([CloudUploadRun]), the real client (refusal bodies classified as the service sends them) and
 * the real refusal mark in preferences; only the recording ([FakeAudio]) and the service ([FakeService]) are fakes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CloudTranscriberRefusalTest {

    @get:Rule val tmp = TemporaryFolder()

    private val prefs = ApplicationProvider.getApplicationContext<Context>()
        .getSharedPreferences("test_cloud_refusal", Context.MODE_PRIVATE)
    private val groq = CloudEndpoint.resolve(TranscriptionService.GROQ, null, null)!!
    private var now = 100L * 24 * 60 * 60 * 1000
    private val refusals = ContainerRefusals(prefs) { now }
    private val alwaysOn = mutableListOf<String>()

    @After
    fun reset() {
        prefs.edit().clear().commit()
        WavProbeVerdicts.resetForTest()
        DebugFaults.readForTest = null
    }

    private val ogg = Request("chunk.ogg", "audio/ogg")
    private val whole = Request("audio.ogg", "audio/ogg")
    private val wav = Request("chunk.wav", "audio/wav")
    private fun bare400() = HttpReply(400, "")

    /** A 3-minute Ogg (goes whole), an 8-minute one (whole, then 2 passes) or a 12-minute one (3 passes). */
    private fun recording(minutes: Int, declared: Boolean = true, samples: Int = 160) = FakeAudio(
        tmp.newFolder(), durationMs = minutes * 60_000L, sizeBytes = minutes * 180_000L, declared = declared,
        wavSamplesPerPass = samples,
    )

    private fun run(audio: CloudAudio, service: FakeService, maxWav: Long = UploadFormat.SINGLE_UPLOAD_MAX_BYTES) =
        CloudUploadRun(groq, CloudTranscriptionClient(service), "k", "he", audio, refusals, { false }, { }, { alwaysOn += it.render() }, maxWav).run()

    private fun rejected(block: () -> Unit): CloudError {
        try {
            block()
        } catch (e: CloudError) {
            return e
        }
        fail("expected a refusal")
        throw AssertionError()
    }

    private fun line(outcome: String) = alwaysOn.single { it.startsWith("cloud container: $outcome (") }

    @Test
    fun `NONE on the whole upload goes to container passes and sets no mark`() {
        val service = FakeService { n, _ -> if (n == 0) bare400() else CloudUploadKit.ok() }
        run(recording(3), service)
        assertEquals(listOf(whole, ogg), service.requests)
        assertEquals(Mark.NOT_MARKED, refusals.check(groq))
        assertEquals("cloud container: NONE→passes ok (status=400, body=0 bytes, token=none)", line("NONE→passes ok"))
    }

    @Test
    fun `audio too long on the whole upload is OTHER, rejected as it came, with no WAV and no mark`() {
        val service = FakeService { _, _ -> HttpReply(400, "", errorBody = "audio too long") }
        val error = rejected { run(recording(3), service) }
        assertEquals(CloudError.Kind.REJECTED, error.kind)
        assertEquals(listOf(whole), service.requests)
        assertEquals(Mark.NOT_MARKED, refusals.check(groq))
        assertEquals("cloud container: OTHER (status=400, body=14 bytes, token=too_long)", line("OTHER"))
    }

    @Test
    fun `a bare 400 on the whole upload and on pass 1, WAV accepted, gives one WAV pass 1, a mark and WAV for the rest`() {
        val service = FakeService { _, request -> if (request.contentType == "audio/ogg") bare400() else CloudUploadKit.ok() }
        run(recording(8), service)
        assertEquals(listOf(whole, ogg, wav, wav), service.requests)
        assertEquals(Mark.REFUSED, refusals.check(groq))
        line("NONE→wav-probe ok (marked)")
    }

    @Test
    fun `a bare 400 on WAV too is the audio refused, said honestly, with exactly one WAV request and no mark`() {
        val service = FakeService { _, _ -> bare400() }
        val error = rejected { run(recording(12), service) }
        assertEquals(listOf(ogg, wav), service.requests)
        assertEquals("Groq refused this recording's audio in both its own format and WAV (HTTP 400).", error.message)
        assertEquals(CloudError.Kind.REJECTED, error.kind)
        assertEquals(Mark.NOT_MARKED, refusals.check(groq))
        line("NONE→wav-probe 400 (rejected)")

        // r3 L1: the next recording this session sends no WAV probe at all.
        val next = FakeService { _, _ -> bare400() }
        val again = rejected { run(recording(12), next) }
        assertEquals(listOf(ogg), next.requests)
        assertEquals(error.message, again.message)
        line("NONE→wav-probe 400 (rejected, this session)")
    }

    @Test
    fun `a WAV probe over the size bound is never sent`() {
        val service = FakeService { _, _ -> bare400() }
        val error = rejected { run(recording(12), service, maxWav = 100L) }
        assertEquals(listOf(ogg), service.requests)
        assertEquals(CloudError.Kind.REJECTED, error.kind)
        assertEquals(Mark.NOT_MARKED, refusals.check(groq))
        line("NONE→wav-probe too large (rejected)")
    }

    @Test
    fun `NONE on pass k is REJECTED with no mark and no WAV`() {
        val service = FakeService { n, _ -> if (n == 1) bare400() else CloudUploadKit.ok() }
        val error = rejected { run(recording(12), service) }
        assertEquals(400, error.httpStatus)
        assertEquals(listOf(ogg, ogg), service.requests)
        assertEquals(Mark.NOT_MARKED, refusals.check(groq))
        line("NONE→rejected at pass 2")
    }

    @Test
    fun `a 415 is FORMAT, so a mark and WAV passes, with no probe`() {
        val service = FakeService { _, request -> if (request.contentType == "audio/ogg") HttpReply(415, "") else CloudUploadKit.ok() }
        run(recording(8), service)
        assertEquals(listOf(whole, wav, wav), service.requests)
        assertEquals(Mark.REFUSED, refusals.check(groq))
        line("FORMAT")
    }

    @Test
    fun `OTHER on container pass 1 is REJECTED with no WAV and no mark`() {
        val service = FakeService { _, _ -> HttpReply(400, "", errorBody = """{"error":"model not found"}""") }
        rejected { run(recording(12), service) }
        assertEquals(listOf(ogg), service.requests)
        assertEquals(Mark.NOT_MARKED, refusals.check(groq))
    }

    @Test
    fun `a real failure on the WAV probe stays a retry, and no verdict is kept`() {
        val service = FakeService { _, request ->
            if (request.contentType == "audio/ogg") bare400() else HttpReply(503, "", retryAfter = "0")
        }
        val error = rejected { run(recording(12), service) }
        assertEquals(CloudError.Kind.RETRY_LATER, error.kind)
        assertEquals(PassRetry.MAX_TRIES, service.wavRequests.size)
        assertFalse(WavProbeVerdicts.isRefused(WavProbeVerdicts.keyOf(groq, "he")))
        assertEquals(Mark.NOT_MARKED, refusals.check(groq))
    }

    @Test
    fun `RECHECK_DUE tries the container once again, and success clears the mark`() {
        refusals.markRefused(groq)
        now += ContainerRefusals.RECHECK_AFTER_MS
        assertEquals(Mark.RECHECK_DUE, refusals.check(groq))
        val service = FakeService { _, _ -> CloudUploadKit.ok() }
        run(recording(3), service)
        assertEquals(listOf(whole), service.requests)
        assertEquals(Mark.NOT_MARKED, refusals.check(groq))
    }

    @Test
    fun `RECHECK_DUE that is refused again for the format marks again`() {
        refusals.markRefused(groq)
        now += ContainerRefusals.RECHECK_AFTER_MS
        val service = FakeService { _, request -> if (request.contentType == "audio/ogg") HttpReply(415, "") else CloudUploadKit.ok() }
        run(recording(3), service)
        assertEquals(listOf(whole, wav), service.requests)
        assertEquals(Mark.REFUSED, refusals.check(groq))
    }

    @Test
    fun `a mark less than a day old goes straight to WAV`() {
        refusals.markRefused(groq)
        now += 60_000L
        val service = FakeService { _, _ -> CloudUploadKit.ok() }
        run(recording(3), service)
        assertEquals(listOf(wav), service.requests)
    }

    @Test
    fun `a clock moved back tries the container instead of keeping WAV for ever`() {
        refusals.markRefused(groq)
        now -= 60_000L
        val service = FakeService { _, _ -> CloudUploadKit.ok() }
        run(recording(3), service)
        assertEquals(listOf(whole), service.requests)
        assertEquals(Mark.NOT_MARKED, refusals.check(groq))
    }

    @Test
    fun `an unknown-length recording with a bare 400 on piece 1 gets one WAV window 1, a mark and WAV for the rest`() {
        val service = FakeService { _, request -> if (request.contentType == "audio/ogg") bare400() else CloudUploadKit.ok() }
        run(recording(12, declared = false), service)
        assertEquals(ogg, service.requests.first())
        assertEquals(1, service.requests.count { it.contentType == "audio/ogg" })
        assertTrue(service.wavRequests.size >= 3)
        assertEquals(Mark.REFUSED, refusals.check(groq))
        line("NONE→wav-probe ok (marked)")
    }

    @Test
    fun `the debug fault fails passes from its index on, unsent, as a passing failure`() {
        DebugFaults.readForTest = { "tx_pass_fail_after=1" }
        val service = FakeService { _, _ -> CloudUploadKit.ok() }
        val error = rejected { run(recording(12), service) }
        assertEquals(CloudError.Kind.RETRY_LATER, error.kind)
        assertEquals(listOf(ogg), service.requests)
    }

    @Test
    fun `the always-on lines carry no body text, no key and no file name`() {
        val service = FakeService { _, _ -> HttpReply(400, "", errorBody = "Dana's call.ogg is too long, key sk-123") }
        rejected { run(recording(3), service) }
        alwaysOn.forEach { lineText ->
            assertFalse(lineText, lineText.contains("Dana") || lineText.contains("sk-") || lineText.contains("call.ogg"))
        }
    }

    // ── Round 2 ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun `a 413 on the whole upload goes to container passes, not WAV (G10E-R1-G-L2)`() {
        val service = FakeService { n, _ -> if (n == 0) HttpReply(413, "") else CloudUploadKit.ok() }
        run(recording(3), service)
        assertEquals(listOf(whole, ogg), service.requests)
        assertEquals(Mark.NOT_MARKED, refusals.check(groq))
    }

    @Test
    fun `RECHECK_DUE on a recording too long to go whole probes container pass 1, and success clears (G10E-R1-G-L2)`() {
        refusals.markRefused(groq)
        now += ContainerRefusals.RECHECK_AFTER_MS
        val service = FakeService { _, _ -> CloudUploadKit.ok() }
        run(recording(12), service)
        assertEquals(listOf(ogg, ogg, ogg), service.requests)
        assertEquals(Mark.NOT_MARKED, refusals.check(groq))
    }

    @Test
    fun `a recheck that ends OTHER keeps the mark another day, so the next run does not probe again (L4k)`() {
        refusals.markRefused(groq)
        now += ContainerRefusals.RECHECK_AFTER_MS
        val service = FakeService { _, _ -> HttpReply(400, "", errorBody = "model not found") }
        rejected { run(recording(3), service) }
        assertEquals(Mark.REFUSED, refusals.check(groq))
        val next = FakeService { _, _ -> CloudUploadKit.ok() }
        run(recording(3), next)
        assertEquals(listOf(wav), next.requests)
    }

    @Test
    fun `a recheck that ends in a passing failure keeps RECHECK_DUE, so the retry probes again`() {
        refusals.markRefused(groq)
        now += ContainerRefusals.RECHECK_AFTER_MS
        val service = FakeService { _, _ -> HttpReply(503, "", retryAfter = "0") }
        rejected { run(recording(3), service) }
        assertEquals(Mark.RECHECK_DUE, refusals.check(groq))
    }

    @Test
    fun `a WAV probe refused for the model passes that error through, uncached (G10E-R1-G-L7)`() {
        val service = FakeService { _, request ->
            if (request.contentType == "audio/ogg") bare400() else HttpReply(400, "", errorBody = "model not found")
        }
        val error = rejected { run(recording(12), service) }
        assertTrue(error.message!!, error.message!!.contains("Check the model name"))
        assertFalse(WavProbeVerdicts.isRefused(WavProbeVerdicts.keyOf(groq, "he")))
        assertEquals(Mark.NOT_MARKED, refusals.check(groq))
    }

    @Test
    fun `a seekable cut that fails on the phone falls back to WAV with an always-on line and no mark (G10E-R1-G-L1)`() {
        val audio = object : CloudAudio by recording(12) {
            override fun remuxPass(plan: List<com.baba.callvault.transcription.ChunkPlan.Chunk>, index: Int, outputFormat: Int): CloudAudioSource.Cut =
                throw IllegalStateException("muxer")
        }
        val service = FakeService { _, _ -> CloudUploadKit.ok() }
        run(audio, service)
        assertEquals(listOf(wav, wav, wav), service.requests)
        assertEquals(Mark.NOT_MARKED, refusals.check(groq))
        assertEquals("cloud container: cut failed (IllegalStateException) → wav passes", alwaysOn.single { it.contains("cut failed") })
    }

    @Test
    fun `a sequential cut that fails on the phone falls back to WAV with an always-on line and no mark (G10E-R1-G-L1)`() {
        val audio = object : CloudAudio by recording(12, declared = false) {
            override fun remuxSequential(outputFormat: Int, stop: () -> Boolean): SequentialRemux.Outcome =
                SequentialRemux.Outcome.Refused.failed(java.io.IOException("x"))
        }
        val service = FakeService { _, _ -> CloudUploadKit.ok() }
        run(audio, service)
        assertTrue(service.requests.isNotEmpty() && service.requests.all { it == wav })
        assertEquals(Mark.NOT_MARKED, refusals.check(groq))
        assertEquals("cloud container: cut failed (IOException) → wav passes", alwaysOn.single { it.contains("cut failed") })
    }

    @Test
    fun `a sequential cut that fails keeps each of our own reasons and any exception class (BabApps 484 round 2, M1)`() {
        val cases = listOf(
            SequentialRemux.Outcome.Refused.notOpened() to "recording not opened",
            SequentialRemux.Outcome.Refused.noAudioTrack() to "no audio track",
            SequentialRemux.Outcome.Refused.failed(java.io.FileNotFoundException("Dana.ogg")) to "FileNotFoundException",
            SequentialRemux.Outcome.Refused.failed(java.io.EOFException()) to "EOFException",
        )
        for ((refused, word) in cases) {
            alwaysOn.clear()
            val audio = object : CloudAudio by recording(12, declared = false) {
                override fun remuxSequential(outputFormat: Int, stop: () -> Boolean): SequentialRemux.Outcome = refused
            }
            run(audio, FakeService { _, _ -> CloudUploadKit.ok() })
            assertEquals("cloud container: cut failed ($word) → wav passes", alwaysOn.single { it.contains("cut failed") })
        }
    }

    @Test
    fun `the container pieces are deleted before the WAV fallback runs (L2k)`() {
        val fake = recording(12, declared = false)
        var piecesLeftDuringWav = -1
        val audio = object : CloudAudio by fake {
            override fun decodeSequential(stop: () -> Boolean, onWindow: (com.baba.callvault.transcription.AudioDecoder.DecodedWindow) -> Unit) {
                piecesLeftDuringWav = fake.pieces.count { it.file.exists() }
                fake.decodeSequential(stop, onWindow)
            }
        }
        val service = FakeService { _, request -> if (request.contentType == "audio/ogg") HttpReply(415, "") else CloudUploadKit.ok() }
        run(audio, service)
        assertEquals(0, piecesLeftDuringWav)
    }
}
