/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.transcripts.CascadeReason

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.ChannelMap
import com.baba.callvault.data.recordings.ImportedRecording
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.transcripts.db.CallSummaryEntry
import com.baba.callvault.data.transcripts.db.SpeakerTurnsEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptState
import com.baba.callvault.testing.IsolatedDbRule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * The orchestration around whisper: state transitions, checkpointing, and what happens when one
 * recording in a batch cannot be transcribed.
 *
 * Deliberately tested apart from [TranscriptionEngine], which loads a native library a JVM test
 * cannot: the engine's own correctness is covered by the instrumented tests, while everything that
 * decides *whether and in what order* it runs is ordinary logic and belongs here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35]) // Robolectric 4.14 max; project targets SDK 36
class TranscriptionRunnerTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun clearCatalog() = runBlocking {
        RecordingCatalog.all(context).forEach { RecordingCatalog.removeName(context, it.displayName, CascadeReason.USER_DELETE) }
    }

    @Test
    fun a_detected_language_is_stored_with_the_transcript_and_decides_its_script() = runBlocking {
        catalogued("auto.ogg")
        val runner = TranscriptionRunner(context) { _, _, _, language, _, _, _ ->
            assertNull("nothing was pinned", language)
            RunToken.required().detectedLanguage = "yue"
            listOf(TranscriptSegment(0L, 1_000L, "电话"))
        }

        runner.runBatch(MODEL_ID, MODEL_PATH, null, listOf("auto.ogg"))

        val stored = transcript("auto.ogg")
        assertEquals("yue", stored?.transcript?.language)
        assertEquals("電話", stored?.segments?.single()?.text)
    }

    @Test
    fun marks_a_recording_done_and_stores_its_segments() = runBlocking {
        // Arrange
        catalogued("ok.ogg")
        val runner = runnerReturning(
            listOf(TranscriptSegment(0, 1000, "שלום"), TranscriptSegment(1000, 2000, "עולם"))
        )

        // Act
        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("ok.ogg"))

        // Assert
        val stored = transcript("ok.ogg")
        assertEquals(TranscriptState.DONE, stored!!.transcript.state)
        assertEquals(listOf("שלום", "עולם"), stored.segments.map { it.text })
        assertEquals(MODEL_ID, stored.transcript.modelId)
    }

    @Test
    fun marks_a_recording_failed_and_carries_on_with_the_rest() = runBlocking {
        // One undecodable file must not stall a whole night's backlog.
        catalogued("bad.ogg")
        catalogued("good.ogg")
        val runner = TranscriptionRunner(context) { _, uri, _, _, _, _, _ ->
            if (uri.toString().contains("bad")) error("cannot decode")
            listOf(TranscriptSegment(0, 1, "fine"))
        }

        // Act
        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("bad.ogg", "good.ogg"))

        // Assert
        assertEquals(TranscriptState.FAILED, transcript("bad.ogg")!!.transcript.state)
        assertEquals(TranscriptState.DONE, transcript("good.ogg")!!.transcript.state)
        assertNotNull("a failure must say why", transcript("bad.ogg")!!.transcript.errorMessage)
    }

    @Test
    fun does_not_transcribe_a_recording_that_is_already_done() = runBlocking {
        // The checkpoint: a job killed after 25 minutes must resume at the next recording, not redo
        // the ones it already paid for.
        catalogued("already.ogg")
        var calls = 0
        val runner = TranscriptionRunner(context) { _, _, _, _, _, _, _ ->
            calls++
            listOf(TranscriptSegment(0, 1, "first pass"))
        }

        // Act — the same recording offered twice, as a resumed run would.
        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("already.ogg"))
        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("already.ogg"))

        // Assert
        assertEquals("re-transcribed work that was already finished", 1, calls)
    }

    @Test
    fun stops_between_recordings_when_asked_to() = runBlocking {
        // WorkManager stops long work; the batch must notice between recordings rather than
        // ploughing through an hour of CPU after being told to stop.
        catalogued("one.ogg")
        catalogued("two.ogg")
        var calls = 0
        val runner = TranscriptionRunner(context) { _, _, _, _, _, _, _ ->
            calls++
            listOf(TranscriptSegment(0, 1, "x"))
        }

        // Act
        runner.runBatch(
            MODEL_ID, MODEL_PATH, LANGUAGE, listOf("one.ogg", "two.ogg"),
            shouldStop = { calls >= 1 }
        )

        // Assert
        assertEquals(1, calls)
    }

    @Test
    fun an_empty_result_is_recorded_as_done_with_no_segments() = runBlocking {
        // Silence is a result, not a failure. Marking it FAILED would invite endless manual retries
        // of a call that genuinely has nothing in it.
        catalogued("silent.ogg")
        val runner = runnerReturning(emptyList())

        // Act
        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("silent.ogg"))

        // Assert
        val stored = transcript("silent.ogg")!!
        assertEquals(TranscriptState.DONE, stored.transcript.state)
        assertTrue(stored.segments.isEmpty())
    }

    @Test
    fun skips_a_recording_that_has_vanished_from_the_catalog() = runBlocking {
        // Deleted between being queued and being reached. Nothing to decode, and nothing to record.
        var calls = 0
        val runner = TranscriptionRunner(context) { _, _, _, _, _, _, _ ->
            calls++
            emptyList()
        }

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("gone.ogg"))

        assertEquals(0, calls)
    }

    @Test
    fun stopping_a_run_leaves_the_recording_offering_to_transcribe_again() = runBlocking {
        // Tapping Stop cancels the coroutine mid-transcribe. Two wrong answers to avoid:
        //  - FAILED: the queue deliberately never re-offers a FAILED recording, so one Stop would
        //    exclude that call from every future automatic run until it was retried by hand. This is
        //    what actually happened on the OP12 on 2026-08-20 — the row went red after a Stop.
        //  - QUEUED: renders as the busy spinner, so in Manual mode the row would spin for ever with
        //    nothing running behind it.
        // Removing the row is the honest state: the row offers "Transcribe" again, and a recording
        // with no transcript row is exactly what the queue considers pending.
        catalogued("stopped.ogg")
        val runner = TranscriptionRunner(context) { _, _, _, _, _, _, _ ->
            // A Stop button writes UserStop on the run's token before it cancels the work (G10 §2.5).
            RunToken.required().interrupt(Interrupt.UserStop)
            throw kotlinx.coroutines.CancellationException("stopped")
        }

        // Act — the cancellation must propagate, so the worker can report it was stopped.
        var propagated = false
        try {
            runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("stopped.ogg"))
        } catch (e: kotlinx.coroutines.CancellationException) {
            propagated = true
        }

        // Assert
        assertTrue("cancellation must not be swallowed", propagated)
        assertNull("a stopped recording must not keep a transcript row", transcript("stopped.ogg"))
        assertTrue(
            "a stopped recording must be offered again",
            TranscriptionQueue.pending(context).contains("stopped.ogg")
        )
    }

    @Test
    fun a_run_stopped_mid_recording_is_not_recorded_as_a_failure() = runBlocking {
        // The case that actually happens on the phone. `whisper_full` is a blocking native call that
        // coroutine cancellation cannot interrupt, so a stopped run does NOT surface as a
        // CancellationException — it surfaces as whatever the engine throws on the way out. Deciding
        // from the exception type therefore misses it, which is why the OP12 still showed a red
        // "failed" row after Stop even once CancellationException was handled. The stop flag is the
        // only reliable signal.
        catalogued("interrupted.ogg")
        var stopping = false
        val runner = TranscriptionRunner(context) { _, _, _, _, _, _, _ ->
            stopping = true                       // the worker has been told to stop…
            error("interrupted")                  // …and the native call dies with an ordinary error
        }

        // Act
        runner.runBatch(
            MODEL_ID, MODEL_PATH, LANGUAGE, listOf("interrupted.ogg"),
            shouldStop = { stopping }
        )

        // Assert: a WorkManager stop is a system stop (G10 H5): the row waits QUEUED, resumable, never FAILED.
        assertEquals("a stopped recording must not be left marked failed", TranscriptState.QUEUED, transcript("interrupted.ogg")!!.transcript.state)
        assertTrue(
            "a stopped recording must be offered again",
            TranscriptionQueue.pending(context).contains("interrupted.ogg")
        )
    }

    @Test
    fun a_run_aborted_part_way_does_not_store_a_half_transcript() = runBlocking {
        // The nastiest of the three, because it looks like success. An aborted `whisper_full` RETURNS
        // NORMALLY with whatever it had decoded so far, so the attempt "succeeds" — storing that would
        // mark the call DONE with a transcript covering only its first few minutes, and DONE is never
        // re-offered by anything.
        catalogued("aborted.ogg")
        val runner = TranscriptionRunner(
            context,
            transcriber = { _, _, _, _, _, _, _ -> RunToken.required().interrupt(Interrupt.UserStop); listOf(TranscriptSegment(0, 1000, "only the first bit")) },
        )

        // Act
        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("aborted.ogg"))

        // Assert
        assertNull("a partial result must not be stored as a transcript", transcript("aborted.ogg"))
        assertTrue(
            "an aborted recording must be offered again",
            TranscriptionQueue.pending(context).contains("aborted.ogg")
        )
    }

    @Test
    fun a_stop_that_beats_the_worker_flag_is_still_not_a_failure() = runBlocking {
        // Stop aborts the engine *before* WorkManager marks the worker stopped. A run unwinding in
        // that window sees shouldStop() == false and used to be recorded as FAILED — which is what put
        // the red error icon on the row after a perfectly ordinary Stop.
        catalogued("raced.ogg")
        val runner = TranscriptionRunner(
            context,
            transcriber = { _, _, _, _, _, _, _ -> RunToken.required().interrupt(Interrupt.UserStop); error("decode stopped") },
        )

        // Act — note shouldStop stays false throughout, as it does in the real race.
        runner.runBatch(
            MODEL_ID, MODEL_PATH, LANGUAGE, listOf("raced.ogg"),
            shouldStop = { false }
        )

        // Assert
        assertNull("a stop must not be recorded as a failure", transcript("raced.ogg"))
    }

    @Test
    fun cloudTurnLabelsStored() = runBlocking {
        val name = "cloud-turns.ogg"
        catalogued(name)
        storeTurns(name, "0:A;2000:B")
        val body = """{"segments":[{"start":0,"end":4,"text":"שלום לך. היי!"}],"words":[
            {"word":"שלום","start":0,"end":1},{"word":"לך","start":1,"end":2},
            {"word":"היי","start":2,"end":4}]}"""
        val runner = runnerReturning(com.baba.callvault.transcription.cloud.VerboseJsonParser.segments(body, "Groq"))
        runner.runBatch("cloud:groq/whisper-large-v3-turbo", MODEL_PATH, "he", listOf(name))
        val rows = transcript(name)!!.segments
        assertEquals(listOf("שלום לך.", "היי!"), rows.map { it.text })
        assertEquals(listOf("A", "B"), rows.map { it.speaker })
    }

    @Test
    fun labels_segments_with_the_side_that_spoke_them() = runBlocking {
        // Arrange: the capture recorded who was talking, as it does on any stereo carrier call.
        catalogued("labelled.ogg")
        storeTurns("labelled.ogg", "0:A;2000:B")
        val runner = runnerReturning(
            listOf(TranscriptSegment(0, 1500, "שלום"), TranscriptSegment(2000, 3500, "היי"))
        )

        // Act
        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("labelled.ogg"))

        // Assert: the neutral channel, never a name — who is who is decided at display time.
        assertEquals(listOf("A", "B"), transcript("labelled.ogg")!!.segments.map { it.speaker })
    }

    @Test
    fun labels_segments_from_turns_the_decode_itself_produced() = runBlocking {
        // Issue #38: a Shizuku recording has no turns from the capture -- scrcpy encodes inside its own
        // process, so the raw channels are never seen. They are worked out from the transcription's own
        // decode instead, and this pins the ORDER that makes that usable.
        //
        // ⚠️ The first version stored them after the segments were written. The turns landed in the
        // database and every segment came out unlabelled -- right data, too late to be used. Measured
        // on the OP9 on 2026-09-20: 31 turns stored, 0 segments labelled, and nothing looked broken.
        catalogued("shizuku.ogg")
        // No storeTurns() here on purpose: the capture gave nothing, exactly as in Shizuku mode.
        val runner = TranscriptionRunner(
            context,
            transcriber = { _, _, _, _, _, speakers, _ ->
                // Stand in for the decode: one side talks, then the other, as decodeRange would offer it.
                speakers?.accept(stereoChunk(ms = 600, left = 0.5, right = 0.0), 57_600, 2, 48_000, 0L)
                speakers?.accept(stereoChunk(ms = 600, left = 0.0, right = 0.5), 57_600, 2, 48_000, 600L)
                listOf(TranscriptSegment(0, 500, "שלום"), TranscriptSegment(700, 1100, "היי"))
            },
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("shizuku.ogg"))

        assertEquals(listOf("A", "B"), transcript("shizuku.ogg")!!.segments.map { it.speaker })
    }

    @Test
    fun a_mono_recording_still_stores_unlabelled_segments() = runBlocking {
        // Every standalone recording is mono and goes through the same path. It must produce no labels
        // and no noise -- not an error, and not a stored row of nothings.
        catalogued("mono.ogg")
        val runner = TranscriptionRunner(
            context,
            transcriber = { _, _, _, _, _, speakers, _ ->
                speakers?.accept(ShortArray(48_000) { 6_000 }, 48_000, 1, 48_000, 0L)
                listOf(TranscriptSegment(0, 1500, "שלום"))
            },
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("mono.ogg"))

        assertEquals(listOf(null), transcript("mono.ogg")!!.segments.map { it.speaker })
    }

    /** Interleaved stereo PCM-16 at a fixed level per channel, as the decoder hands it over. */
    private fun stereoChunk(ms: Int, left: Double, right: Double): ShortArray {
        val frames = 48_000 * ms / 1000
        val out = ShortArray(frames * 2)
        for (i in 0 until frames) {
            out[i * 2] = (left * Short.MAX_VALUE).toInt().toShort()
            out[i * 2 + 1] = (right * Short.MAX_VALUE).toInt().toShort()
        }
        return out
    }

    @Test
    fun stores_unlabelled_segments_when_the_capture_recorded_no_turns() = runBlocking {
        // A mono capture, a daemon too old to report turns, or any call recorded before speaker
        // tracking existed. Unlabelled is the ordinary case, not a failure.
        catalogued("plain.ogg")
        val runner = runnerReturning(listOf(TranscriptSegment(0, 1500, "שלום")))

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("plain.ogg"))

        assertEquals(listOf(null), transcript("plain.ogg")!!.segments.map { it.speaker })
    }

    @Test
    fun transcribes_a_recording_of_any_length() = runBlocking {
        // No length limit: a three-hour call is decoded and stored like a short one.
        catalogued("marathon.ogg")
        var calls = 0
        val runner = TranscriptionRunner(
            context,
            audioDurationMs = { THREE_HOURS_MS },
            transcriber = { _, _, _, _, _, _, _ ->
                calls++
                listOf(TranscriptSegment(0, 1000, "שלום"))
            }
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("marathon.ogg"))

        assertEquals(1, calls)
        assertEquals(TranscriptState.DONE, transcript("marathon.ogg")!!.transcript.state)
    }

    @Test
    fun a_transcript_in_the_wrong_alphabet_is_decoded_again_and_the_recovered_one_is_stored() = runBlocking {
        // Measured on the OP12 and then on the OP9 with the same file: Hebrew pinned, lang=he, no prompt,
        // and "בדיקה, בדיקה" came back as this English. Nothing in the pipeline was broken.
        catalogued("tipped.ogg")
        val asked = mutableListOf<Pair<DecodeSettings, Boolean>>()
        val runner = TranscriptionRunner(
            context,
            audioDurationMs = { 12_000L },
            transcriber = { _, _, _, _, _, speakers, settings ->
                asked += settings to (speakers != null)
                if (settings == DecodeSettings.DEFAULT) listOf(TranscriptSegment(0, 1000, "God, God, God, God, God is 1 plus 12."))
                else listOf(TranscriptSegment(0, 1000, "בדיקה, בדיקה, בדיקה זה 1 פלוס 12."))
            }
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("tipped.ogg"))

        assertEquals(listOf("בדיקה, בדיקה, בדיקה זה 1 פלוס 12."), transcript("tipped.ogg")!!.segments.map { it.text })
        // The ordinary decode first, with the speaker detector; then the first fallback, WITHOUT it —
        // the first decode already heard the whole file, and hearing it again would count every turn twice.
        assertEquals(listOf(DecodeSettings.DEFAULT to true, WrongScriptRetry.FALLBACKS.first() to false), asked)
    }

    @Test
    fun a_long_recording_in_the_wrong_alphabet_is_not_decoded_again() = runBlocking {
        catalogued("long-english.ogg")
        var decodes = 0
        val runner = TranscriptionRunner(
            context,
            audioDurationMs = { WrongScriptRetry.MAX_RETRY_AUDIO_MS + 1 },
            transcriber = { _, _, _, _, _, _, _ ->
                decodes++
                listOf(TranscriptSegment(0, 1000, "An hour of English under a Hebrew pin is a wrong setting."))
            }
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("long-english.ogg"))

        assertEquals(1, decodes)
        assertEquals(TranscriptState.DONE, transcript("long-english.ogg")!!.transcript.state)
    }

    @Test
    fun a_transcript_that_is_one_word_repeated_is_retried_and_a_real_retry_is_stored() = runBlocking {
        // BabApps item 139: a Hindi call under an English pin came back as "foreign" in every segment.
        catalogued("looped.ogg")
        val asked = mutableListOf<DecodeSettings>()
        val runner = TranscriptionRunner(
            context,
            audioDurationMs = { 60_000L },
            transcriber = { _, _, _, _, _, _, settings ->
                asked += settings
                if (settings == DecodeSettings.DEFAULT) listOf(TranscriptSegment(0, 1000, "foreign foreign foreign foreign foreign foreign foreign foreign"))
                else listOf(TranscriptSegment(0, 1000, "Hello, this is a real sentence."))
            }
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, "en", listOf("looped.ogg"))

        assertEquals(TranscriptState.DONE, transcript("looped.ogg")!!.transcript.state)
        assertEquals(listOf("Hello, this is a real sentence."), transcript("looped.ogg")!!.segments.map { it.text })
        assertEquals(listOf(DecodeSettings.DEFAULT, WrongScriptRetry.FALLBACKS.first()), asked)
    }

    @Test
    fun a_transcript_that_stays_junk_is_not_saved_and_the_run_says_why() = runBlocking {
        catalogued("foreign.ogg")
        val told = mutableListOf<TranscriptNotice.Outcome>()
        var peakAsked = 0
        val runner = TranscriptionRunner(
            context,
            audioDurationMs = { 60_000L },
            peakLevel = { peakAsked++; 0.0123 },
            onFinished = { _, outcome -> told += outcome },
            transcriber = { _, _, _, _, _, _, _ ->
                listOf(
                    TranscriptSegment(0, 1000, "foreign foreign foreign foreign foreign foreign foreign"),
                    TranscriptSegment(29_000, 30_000, "foreign foreign foreign foreign foreign foreign foreign"),
                )
            }
        )

        val finished = runner.runOne(MODEL_ID, MODEL_PATH, "en", "foreign.ogg")

        assertEquals(false, finished)
        val stored = transcript("foreign.ogg")!!
        assertEquals(TranscriptState.FAILED, stored.transcript.state)
        assertTrue("no junk segments may be stored", stored.segments.isEmpty())
        assertEquals(listOf(TranscriptNotice.Outcome.FailedNoSpeech), told)
        assertEquals("the peak is read once, for the log line", 1, peakAsked)
    }

    @Test
    fun a_short_real_reply_is_never_taken_for_junk() = runBlocking {
        catalogued("short.ogg")
        val runner = runnerReturning(listOf(TranscriptSegment(0, 1000, "Yes yes, bye")))

        runner.runBatch(MODEL_ID, MODEL_PATH, "en", listOf("short.ogg"))

        assertEquals(TranscriptState.DONE, transcript("short.ogg")!!.transcript.state)
    }

    @Test
    fun a_recording_of_unknown_length_in_the_wrong_alphabet_is_not_decoded_again() = runBlocking {
        // The retry is bounded by length; with no length there is no bound, so there is no retry.
        catalogued("undated-english.ogg")
        var decodes = 0
        val runner = TranscriptionRunner(
            context,
            audioDurationMs = { UNKNOWN_LENGTH_MS },
            transcriber = { _, _, _, _, _, _, _ ->
                decodes++
                listOf(TranscriptSegment(0, 1000, "God, God, God, God, God is 1 plus 12."))
            }
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("undated-english.ogg"))

        assertEquals(1, decodes)
        assertEquals(TranscriptState.DONE, transcript("undated-english.ogg")!!.transcript.state)
    }

    @Test
    fun transcribes_a_recording_whose_length_is_unknown() = runBlocking {
        // A container that declares no duration is ordinary; it must still be transcribed.
        catalogued("undated.ogg")
        val runner = TranscriptionRunner(
            context,
            audioDurationMs = { UNKNOWN_LENGTH_MS },
            transcriber = { _, _, _, _, _, _, _ -> listOf(TranscriptSegment(0, 1000, "שלום")) }
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("undated.ogg"))

        assertEquals(TranscriptState.DONE, transcript("undated.ogg")!!.transcript.state)
    }

    // ---- the file the user asked us to read and not to keep

    @Test
    fun a_transcribed_transcribe_only_import_loses_its_catalog_row_but_keeps_its_words() = runBlocking {
        // The whole point of the feature: the transcript is what was wanted, so it must outlive the
        // audio. Calling the ordinary delete here would run the transcript cascade and wipe the text
        // that had just been produced — which is the defect this path exists to avoid.
        val name = transcribeOnlyName()
        catalogued(name)
        val runner = runnerReturning(listOf(TranscriptSegment(0, 1000, "שלום")))

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf(name))

        val stored = transcript(name)
        assertEquals(TranscriptState.DONE, stored!!.transcript.state)
        assertEquals(listOf("שלום"), stored.segments.map { it.text })
        assertNull(
            "the catalog row must go, or it dangles with no copy behind it",
            RecordingCatalog.all(context).firstOrNull { it.displayName == name },
        )
    }

    @Test
    fun a_failed_transcribe_only_run_keeps_its_audio_and_its_row() = runBlocking {
        // Losing the audio AND the words is the one outcome that must be impossible. A failure is
        // retryable, and a retry needs the file.
        val name = transcribeOnlyName()
        catalogued(name)
        val runner = TranscriptionRunner(context) { _, _, _, _, _, _, _ -> error("cannot decode") }

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf(name))

        assertEquals(TranscriptState.FAILED, transcript(name)!!.transcript.state)
        assertNotNull(
            "a failed run must leave the audio catalogued",
            RecordingCatalog.all(context).firstOrNull { it.displayName == name },
        )
    }

    @Test
    fun a_stopped_transcribe_only_run_keeps_its_audio() = runBlocking {
        // A stop removes the transcript row, so nothing at all would account for the file if the
        // audio went too. It stays, and RecordingsRepository puts it back where it can be seen.
        val name = transcribeOnlyName()
        catalogued(name)
        val runner = TranscriptionRunner(
            context,
            transcriber = { _, _, _, _, _, _, _ -> RunToken.required().interrupt(Interrupt.UserStop); listOf(TranscriptSegment(0, 1000, "only the first bit")) },
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf(name))

        assertNull("a partial result must not be stored", transcript(name))
        assertNotNull(
            "a stopped run must leave the audio catalogued",
            RecordingCatalog.all(context).firstOrNull { it.displayName == name },
        )
    }

    @Test
    fun a_kept_import_is_never_deleted_by_a_finished_transcription() = runBlocking {
        val name = ImportedRecording.nameFor(IMPORTED_AT, label = "voice note", extension = ".ogg")
        catalogued(name)
        val runner = runnerReturning(listOf(TranscriptSegment(0, 1000, "שלום")))

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf(name))

        assertNotNull(
            "an import the user asked to keep must survive being transcribed",
            RecordingCatalog.all(context).firstOrNull { it.displayName == name },
        )
    }

    // ---- what the shade is told, which is the only sign a background run ever gives

    @Test
    fun reports_a_stored_transcript_once_it_is_really_stored() = runBlocking {
        // Reported after the words and the DONE row, never before: a notification that arrived first
        // would promise a transcript the user could tap through to and not find.
        catalogued("said.ogg")
        val reported = mutableListOf<Pair<String, TranscriptNotice.Outcome>>()
        val runner = TranscriptionRunner(
            context,
            onFinished = { name, outcome -> reported += name to outcome },
            transcriber = { _, _, _, _, _, _, _ -> listOf(TranscriptSegment(0, 1000, "שלום")) },
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("said.ogg"))

        assertEquals(listOf("said.ogg" to TranscriptNotice.Outcome.Stored), reported)
        assertEquals(TranscriptState.DONE, transcript("said.ogg")!!.transcript.state)
    }

    @Test
    fun reports_a_failure_too() = runBlocking {
        // A failure was exactly as silent as a success: a red icon on a page nobody had been given a
        // reason to open.
        catalogued("broken.ogg")
        val reported = mutableListOf<Pair<String, TranscriptNotice.Outcome>>()
        val runner = TranscriptionRunner(
            context,
            onFinished = { name, outcome -> reported += name to outcome },
            transcriber = { _, _, _, _, _, _, _ -> error("cannot decode") },
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("broken.ogg"))

        assertEquals(listOf("broken.ogg" to TranscriptNotice.Outcome.Failed), reported)
    }

    @Test
    fun a_send_waiting_for_the_http_OK_is_stored_with_its_code_and_told_as_such() = runBlocking {
        // General r1 M1: the OK finds exactly these rows, and the notice says where it is given.
        catalogued("waits.ogg")
        val reported = mutableListOf<Pair<String, TranscriptNotice.Outcome>>()
        val runner = TranscriptionRunner(
            context,
            onFinished = { name, outcome -> reported += name to outcome },
            transcriber = { _, _, _, _, _, _, _ -> throw com.baba.callvault.transcription.cloud.CloudError.httpOkNeeded() },
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("waits.ogg"))

        assertEquals(listOf("waits.ogg" to TranscriptNotice.Outcome.FailedNeedsHttpOk), reported)
        assertEquals(TranscriptState.FAILED, transcript("waits.ogg")!!.transcript.state)
        assertEquals(com.baba.callvault.transcription.cloud.CloudError.HTTP_OK_NEEDED, transcript("waits.ogg")!!.transcript.errorMessage)
    }

    // ---- "Transcribe again" (#72): the old text must survive anything but a successful new run ----

    @Test
    fun a_junk_transcript_after_a_wrong_script_retry_decodes_each_fallback_once() = runBlocking {
        // C177: the wrong-script pass and the junk pass walked the same three fallbacks with identical inputs,
        // up to seven full decodes (each reloading the model) for one recording.
        catalogued("both.ogg")
        val asked = mutableListOf<DecodeSettings>()
        val runner = TranscriptionRunner(
            context,
            audioDurationMs = { 60_000L },
            transcriber = { _, _, _, _, _, _, settings ->
                asked += settings
                listOf(TranscriptSegment(0, 1000, "foreign foreign foreign foreign foreign foreign foreign foreign"))
            }
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, "he", listOf("both.ogg"))

        assertEquals(
            "the first decode, then every fallback exactly once",
            listOf(DecodeSettings.DEFAULT) + WrongScriptRetry.FALLBACKS,
            asked,
        )
        assertEquals(TranscriptState.FAILED, transcript("both.ogg")!!.transcript.state)
    }

    @Test
    fun a_junk_fallback_found_by_the_wrong_script_pass_is_not_decoded_again_by_the_junk_pass() = runBlocking {
        // The first fallback is in the right script but junk; the junk pass must reuse it, not repeat it.
        catalogued("rescue.ogg")
        val asked = mutableListOf<DecodeSettings>()
        val runner = TranscriptionRunner(
            context,
            audioDurationMs = { 60_000L },
            transcriber = { _, _, _, _, _, _, settings ->
                asked += settings
                when (settings) {
                    DecodeSettings.DEFAULT -> listOf(TranscriptSegment(0, 1000, "this is plainly english text"))
                    WrongScriptRetry.FALLBACKS[0] -> listOf(TranscriptSegment(0, 1000, "שלום ".repeat(10).trim()))
                    else -> listOf(TranscriptSegment(0, 1000, "שלום עולם זה משפט אמיתי של שיחה"))
                }
            }
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, "he", listOf("rescue.ogg"))

        assertEquals(asked.distinct(), asked)
        assertEquals(listOf("שלום עולם זה משפט אמיתי של שיחה"), transcript("rescue.ogg")!!.segments.map { it.text })
    }

    @Test
    fun a_retried_run_learns_the_speed_of_its_first_decode_only() = runBlocking {
        // C144: the stored real-time factor included every retry decode, learning the phone as 2-5x slower.
        catalogued("slow.ogg")
        var decodes = 0
        val runner = TranscriptionRunner(
            context,
            audioDurationMs = { 60_000L },
            transcriber = { _, _, _, _, _, _, _ ->
                decodes++
                ShadowSystemClock.advanceBy(Duration.ofSeconds(if (decodes == 1) 30L else 60L))
                listOf(TranscriptSegment(0, 1000, "this is plainly english text"))
            }
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, "he", listOf("slow.ogg"))

        assertTrue("the wrong-script retry must have run", decodes > 1)
        val rtf = com.baba.callvault.data.AppPreferences(context).getTranscriptionRtf(MODEL_ID)!!
        assertEquals("30 s of work over 60 s of audio", 0.5, rtf, 0.05)
    }

    @Test
    fun a_failed_redo_keeps_the_old_summary() = runBlocking {
        // C73: the summary was deleted when the redo was queued, whatever happened to the run afterwards.
        queuedRedoOf("sum-fail.ogg", listOf("old"))
        TranscriptDatabase.get(context).summaryDao().upsert(CallSummaryEntry("sum-fail.ogg", "{}", "m", createdAt = 1L, searchText = "old"))
        com.baba.callvault.data.transcripts.TranscribeAgainBackup.deleteSummaryWhenDone(context, "sum-fail.ogg")
        val runner = TranscriptionRunner(context, transcriber = { _, _, _, _, _, _, _ -> error("server unreachable") })

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("sum-fail.ogg"))

        assertNotNull(TranscriptDatabase.get(context).summaryDao().summary("sum-fail.ogg"))
        assertEquals(listOf("old"), transcript("sum-fail.ogg")!!.segments.map { it.text })
    }

    @Test
    fun a_stopped_redo_keeps_the_old_summary() = runBlocking {
        queuedRedoOf("sum-stop.ogg", listOf("old"))
        TranscriptDatabase.get(context).summaryDao().upsert(CallSummaryEntry("sum-stop.ogg", "{}", "m", createdAt = 1L, searchText = "old"))
        com.baba.callvault.data.transcripts.TranscribeAgainBackup.deleteSummaryWhenDone(context, "sum-stop.ogg")
        val runner = TranscriptionRunner(
            context,
            transcriber = { _, _, _, _, _, _, _ -> RunToken.required().interrupt(Interrupt.UserStop); listOf(TranscriptSegment(0, 1, "partial")) },
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("sum-stop.ogg"))

        assertNotNull(TranscriptDatabase.get(context).summaryDao().summary("sum-stop.ogg"))
    }

    @Test
    fun a_successful_redo_with_the_box_ticked_deletes_the_summary_and_a_plain_one_keeps_it() = runBlocking {
        queuedRedoOf("sum-ok.ogg", listOf("old"))
        queuedRedoOf("sum-keep.ogg", listOf("old"))
        val summaries = TranscriptDatabase.get(context).summaryDao()
        summaries.upsert(CallSummaryEntry("sum-ok.ogg", "{}", "m", createdAt = 1L, searchText = "old"))
        summaries.upsert(CallSummaryEntry("sum-keep.ogg", "{}", "m", createdAt = 1L, searchText = "old"))
        com.baba.callvault.data.transcripts.TranscribeAgainBackup.deleteSummaryWhenDone(context, "sum-ok.ogg")

        runnerReturning(listOf(TranscriptSegment(0, 1000, "new")))
            .runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("sum-ok.ogg", "sum-keep.ogg"))

        assertNull(summaries.summary("sum-ok.ogg"))
        assertNotNull(summaries.summary("sum-keep.ogg"))
    }

    /** A finished transcript of [name], then turned into a queued "transcribe again" exactly as the dialog does. */
    private suspend fun queuedRedoOf(name: String, oldWords: List<String>) {
        catalogued(name)
        runnerReturning(oldWords.mapIndexed { i, w -> TranscriptSegment(i * 1000L, i * 1000L + 900, w) })
            .runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf(name))
        val dao = TranscriptDatabase.get(context).transcriptDao()
        com.baba.callvault.data.transcripts.TranscribeAgainBackup.save(context, dao.findTranscript(name)!!)
        dao.upsertTranscript(TranscriptEntry(displayName = name, state = TranscriptState.QUEUED, updatedAt = 1L))
    }

    @Test
    fun a_failed_transcribe_again_keeps_the_old_words_and_says_so() = runBlocking {
        queuedRedoOf("redo.ogg", listOf("B'dika", "B'dika"))
        val reported = mutableListOf<Pair<String, TranscriptNotice.Outcome>>()
        val runner = TranscriptionRunner(
            context,
            onFinished = { name, outcome -> reported += name to outcome },
            transcriber = { _, _, _, _, _, _, _ -> error("server unreachable") },
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("redo.ogg"))

        val stored = transcript("redo.ogg")!!
        assertEquals(TranscriptState.DONE, stored.transcript.state)
        assertEquals(listOf("B'dika", "B'dika"), stored.segments.map { it.text })
        assertEquals(listOf("redo.ogg" to TranscriptNotice.Outcome.FailedPreviousKept), reported)
        assertNull(com.baba.callvault.data.transcripts.TranscribeAgainBackup.peek(context, "redo.ogg"))
    }

    @Test
    fun a_stop_whose_handler_restored_first_never_deletes_the_old_words() = runBlocking {
        // Measured on the OP9 (2026-11-05): Stop's own cleanup put the old row back and forgot the backup;
        // the run then unwound, found no backup, and deleted the transcript as if it were a first run.
        queuedRedoOf("race.ogg", listOf("תודה רבה"))
        val dao = TranscriptDatabase.get(context).transcriptDao()
        val runner = TranscriptionRunner(
            context,
            transcriber = { _, _, _, _, _, _, _ -> RunToken.required().interrupt(Interrupt.UserStop);
                runBlocking { com.baba.callvault.data.transcripts.TranscribeAgainBackup.restore(context, dao, "race.ogg") }
                error("decode stopped")
            },
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("race.ogg"), shouldStop = { false })

        val stored = transcript("race.ogg")
        assertNotNull("the old transcript must survive the stop", stored)
        assertEquals(TranscriptState.DONE, stored!!.transcript.state)
        assertEquals(listOf("תודה רבה"), stored.segments.map { it.text })
    }

    @Test
    fun a_successful_transcribe_again_replaces_the_words_and_forgets_the_old_row() = runBlocking {
        queuedRedoOf("fixed.ogg", listOf("B'dika"))

        runnerReturning(listOf(TranscriptSegment(0, 1000, "בדיקה")))
            .runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("fixed.ogg"))

        val stored = transcript("fixed.ogg")!!
        assertEquals(TranscriptState.DONE, stored.transcript.state)
        assertEquals(listOf("בדיקה"), stored.segments.map { it.text })
        assertNull(com.baba.callvault.data.transcripts.TranscribeAgainBackup.peek(context, "fixed.ogg"))
    }

    @Test
    fun a_plain_retry_after_a_leftover_backup_never_restores_a_row_without_words() = runBlocking {
        queuedRedoOf("plain.ogg", listOf("old"))
        com.baba.callvault.data.transcripts.TranscriptRepository.resetForRun(context, "plain.ogg")
        val runner = TranscriptionRunner(context, transcriber = { _, _, _, _, _, _, _ -> error("cannot decode") })

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("plain.ogg"))

        assertEquals(TranscriptState.FAILED, transcript("plain.ogg")!!.transcript.state)
    }

    @Test
    fun says_when_the_audio_went_with_the_transcript() = runBlocking {
        // The "Transcribe only" import: its file is deleted as the words land, so this notification
        // is not a convenience but the app's only account of what became of it.
        val name = transcribeOnlyName("shared note")
        catalogued(name)
        val reported = mutableListOf<Pair<String, TranscriptNotice.Outcome>>()
        val runner = TranscriptionRunner(
            context,
            onFinished = { n, outcome -> reported += n to outcome },
            transcriber = { _, _, _, _, _, _, _ -> listOf(TranscriptSegment(0, 1000, "שלום")) },
        )

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf(name))

        assertEquals(listOf(name to TranscriptNotice.Outcome.StoredAndAudioDeleted), reported)
    }

    @Test
    fun says_nothing_about_deleted_audio_while_the_verify_is_still_pending() = runBlocking {
        // Row 62 (BabApps #528): the catalog does not hold the import yet, so the verify is PENDING and the audio is KEPT (the
        // app-start settle deletes it later, or not). "Not in the catalog" must not read as "audio deleted".
        val name = transcribeOnlyName("pending verify")
        val reported = mutableListOf<Pair<String, TranscriptNotice.Outcome>>()
        val runner = TranscriptionRunner(
            context,
            onFinished = { n, outcome -> reported += n to outcome },
            transcriber = { _, _, _, _, _, _, _ -> listOf(TranscriptSegment(0, 1000, "שלום")) },
        )
        // The run sees a row, but the catalog does not hold it when the verify asks (and when the notice asks): PENDING, audio kept.
        runner.catalogRow = {
            Result.success(RecordingEntry(name, localUri = "content://local/$name", localSizeBytes = 100L, lastModified = 10L, origin = RecordingOrigin.IMPORTED))
        }

        runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf(name))

        assertEquals(listOf(name to TranscriptNotice.Outcome.Stored), reported)
    }

    @Test
    fun a_shade_that_cannot_be_written_to_does_not_lose_a_transcript() = runBlocking {
        // The reporting is the least important thing that happens on the success path: the words are
        // already stored, and a NotificationManager that throws must not turn a finished
        // transcription into a failed one.
        catalogued("noisy.ogg")
        val runner = TranscriptionRunner(
            context,
            onFinished = { _, _ -> error("no notification manager") },
            transcriber = { _, _, _, _, _, _, _ -> listOf(TranscriptSegment(0, 1000, "שלום")) },
        )

        val transcribed = runner.runBatch(MODEL_ID, MODEL_PATH, LANGUAGE, listOf("noisy.ogg"))

        assertEquals(1, transcribed)
        assertEquals(TranscriptState.DONE, transcript("noisy.ogg")!!.transcript.state)
    }

    /**
     * [label] is a parameter because Robolectric keeps one transcripts database for the whole class:
     * two tests sharing a name would find the first one's DONE row, and the second would skip the
     * run it was written to exercise — silently, since skipping is what a resumed batch is meant to do.
     */
    private fun transcribeOnlyName(label: String = "voice note") = ImportedRecording.nameFor(
        importedAtMillis = IMPORTED_AT,
        label = label,
        extension = ".ogg",
        kind = ImportedRecording.Kind.TRANSCRIBE_ONLY,
    )

    private suspend fun storeTurns(name: String, encoded: String) {
        TranscriptDatabase.get(context).speakerTurnsDao().upsert(
            SpeakerTurnsEntry(
                displayName = name,
                turns = encoded,
                outgoing = true,
                observedMap = ChannelMap.UNKNOWN.key,
                updatedAt = 1L
            )
        )
    }

    private fun runnerReturning(segments: List<TranscriptSegment>) =
        TranscriptionRunner(context) { _, _, _, _, _, _, _ -> segments }

    private suspend fun catalogued(name: String) {
        RecordingCatalog.recordLocal(context, name, "content://local/$name".toUri(), 10L, 100L, origin = RecordingOrigin.RECORDED)
    }

    private suspend fun transcript(name: String) =
        TranscriptDatabase.get(context).transcriptDao().observe(name).first()

    private companion object {
        const val MODEL_ID = "small-q5_1"
        const val MODEL_PATH = "/models/small.bin"
        const val LANGUAGE = "he"

        /** 2026-09-16; only the shape of the stamp an import name carries matters. */
        const val IMPORTED_AT = 1_789_567_810_000L

        const val THREE_HOURS_MS = 3L * 60 * 60 * 1000

        /** What a container that declares no duration reports. */
        const val UNKNOWN_LENGTH_MS = 0L
    }
}
