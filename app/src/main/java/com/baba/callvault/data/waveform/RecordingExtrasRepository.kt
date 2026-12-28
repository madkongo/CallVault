/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.waveform

import android.content.Context
import android.net.Uri
import com.baba.callvault.data.transcripts.db.RecordingNoteDao
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.RecordingWaveformEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.onceTranscriptsExist
import com.baba.callvault.system.interop.TranscriptSidecar
import com.baba.callvault.transcription.AudioDecoder
import com.baba.callvault.transcription.ChunkPlan
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * The two things attached to a recording that are neither the audio nor its transcript: what the user
 * wrote about it, and the shape used to draw it.
 */
object RecordingExtrasRepository {

    private const val TAG = "CV:RecordingExtras"

    /** How long a failed draw is left alone by the background pre-draw (R39). */
    private const val DRAW_RETRY_AFTER_MS = 24L * 60 * 60 * 1000

    private fun dao(context: Context) = TranscriptDatabase.get(context).noteDao()

    /** The note for [displayName], empty when there is none. */
    fun note(context: Context, displayName: String): Flow<String> {
        // Do not materialise a database just to find out a recording has no note — most never will.
        // Until it exists the flow says "empty" and then follows the live query, so a screen opened
        // before the first transcription does not stay empty after it (C164).
        return onceTranscriptsExist(context, "") { db ->
            db.noteDao().observeNote(displayName).map { it?.text.orEmpty() }
        }
    }

    /** Every non-blank note by recording name, for the list's note strip (#688); empty until the database exists (C164). */
    fun allNotes(context: Context): Flow<Map<String, String>> = onceTranscriptsExist(context, emptyMap()) { notesOf(it) }

    /** [allNotes] over one database; a seam for tests. */
    internal fun notesOf(db: TranscriptDatabase): Flow<Map<String, String>> =
        db.noteDao().observeAllNotes().map { rows -> rows.filter { it.text.isNotBlank() }.associate { it.displayName to it.text } }

    /**
     * Saves [text], or removes the note when it has been emptied, then rewrites the sidecar. For a writer that is itself
     * the owner of the note (merge); every UI save goes through [com.baba.callvault.data.UserWrites], which calls
     * [writeNoteRow] in its FIFO and [refreshSidecar] outside it (G11-A, #268).
     */
    suspend fun saveNote(context: Context, displayName: String, text: String) {
        writeNoteRow(context, displayName, text)
        refreshSidecar(context, displayName)
    }

    /** The Room half of a note save: one short write. Throws what Room throws (SQLiteFull), so the caller can keep the text. */
    suspend fun writeNoteRow(context: Context, displayName: String, text: String) {
        val dao = dao(context)
        if (text.isBlank()) {
            dao.deleteNote(displayName)
        } else {
            dao.upsertNote(
                RecordingNoteEntry(
                    displayName = displayName,
                    text = text,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    /**
     * Keeps the beside-the-audio transcript/notes file in step with the edited note (no-op when the sidecar setting is off
     * and no file exists; never throws). The note is already in Room, so only the timing of the file changes: off the
     * calling thread, because listing the folder can take seconds on a big one, and one rewrite per burst of saves,
     * because the file is rebuilt from Room when it is written (C74).
     */
    suspend fun refreshSidecar(context: Context, displayName: String) {
        sidecarWrites.run(displayName) {
            withContext(Dispatchers.IO) { sidecarWriter(context, displayName) }
        }
    }

    private val sidecarWrites = SingleFlightPerKey()

    /** What rewrites the sidecar after a note save. A seam for tests; always [TranscriptSidecar] in the app. */
    internal var sidecarWriter: suspend (Context, String) -> Unit = { context, name ->
        TranscriptSidecar.applyFor(context, name)
    }

    /**
     * The recording's cached shape as it changes: empty until drawn, then the bars.
     *
     * The open recording's page watches this instead of drawing for itself, because a long call
     * takes minutes to draw and a draw owned by the page died the moment the page closed (issue #63).
     * The drawing itself is queued with [WaveformDrawWorker], which outlives the page.
     */
    fun observeWaveform(context: Context, displayName: String): Flow<FloatArray> =
        dao(context).observeWaveform(displayName).map { cached ->
            cached?.let { Waveform.decode(it) } ?: FloatArray(0)
        }

    /** Who asked for a draw: the Home pre-draw in the background, or the user by opening the recording's page. */
    enum class DrawRequest { BACKGROUND, PAGE }

    /** How a draw ended. Only [DREW] and [SETTLED] leave nothing to do; [BUSY] and [YIELDED] want another try later. */
    enum class DrawResult { DREW, SETTLED, BUSY, YIELDED, FAILED, SKIPPED_FAILED_BEFORE }

    /** The file a page draw was asked for, so a draw that failed once this run is not repeated for the same bytes. */
    data class DrawFile(val size: Long, val modifiedAt: Long)

    /** Thrown by the between-windows check of a background decode when a page wants the decode right. Never leaves [draw]. */
    private class StepAside : RuntimeException(null, null, false, false)

    /** Page draws that failed in this process, by name, size and mtime (§4.1): the marker's day-long rest does not stop a user's open, this does. */
    private val pageDrawsFailed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun drawKey(name: String, file: DrawFile?) = "$name|${file?.size ?: -1L}|${file?.modifiedAt ?: -1L}"

    /** What decodes the audio, between-windows check included. A seam for tests; always [drawShape] in the app. */
    internal var drawer: (Context, Uri, () -> Unit) -> FloatArray = { context, uri, checkpoint -> drawShape(context, uri, checkpoint) }

    /** The real decoder, for a test that put its own in [drawer] and must put this one back. */
    internal fun defaultDrawerForTest(context: Context, uri: Uri, checkpoint: () -> Unit): FloatArray = drawShape(context, uri, checkpoint)

    /** Test seam: forget the failed page draws of an earlier test (SharedStateReset). */
    internal fun forgetPageDrawFailuresForTest() = pageDrawsFailed.clear()

    /**
     * Draws [displayName]'s shape and caches it, unless it is already cached or this [request] has no business drawing (G11-C §4.1).
     *
     * Decoding is the expensive part (about twelve seconds for a ninety-minute call), so it happens once and the result is stored. One
     * decode runs at a time in the whole process ([WaveformDecodePermit]).
     *  - [DrawRequest.BACKGROUND] honours the failed-draw marker for a day, takes the right only if it is free, and steps aside
     *    between windows when a page waits, writing nothing.
     *  - [DrawRequest.PAGE] ignores the marker (the user opened the recording and wants its bars), waits for the right, and is not
     *    stopped by anything but cancellation (the user left the page): then it writes nothing, no marker.
     * A failure leaves the marker; a page draw also remembers the failure for this run, so reopening an unreadable file does not decode it
     * again and again.
     */
    suspend fun draw(context: Context, displayName: String, uri: Uri, request: DrawRequest, file: DrawFile? = null): DrawResult =
        withContext(Dispatchers.IO) {
            val dao = dao(context)
            val cached = dao.waveform(displayName)
            if (cached != null && cached.isNotBlank() && Waveform.decode(cached).isNotEmpty()) return@withContext DrawResult.SETTLED
            val key = drawKey(displayName, file)
            when (request) {
                DrawRequest.BACKGROUND ->
                    if (isPredrawSettled(cached, dao.waveformUpdatedAt(displayName), System.currentTimeMillis())) return@withContext DrawResult.SETTLED
                DrawRequest.PAGE ->
                    if (key in pageDrawsFailed && isPredrawSettled(cached, dao.waveformUpdatedAt(displayName), System.currentTimeMillis())) {
                        CallEndLog.record(context, SafeLine.of(UiLines.WAVEFORM_PAGE_DRAW_ALREADY_FAILED))
                        return@withContext DrawResult.SKIPPED_FAILED_BEFORE
                    }
            }

            when (request) {
                DrawRequest.PAGE -> WaveformDecodePermit.acquirePage()
                DrawRequest.BACKGROUND -> if (!WaveformDecodePermit.tryAcquireBackground()) return@withContext DrawResult.BUSY
            }
            try {
                val job = currentCoroutineContext()[Job]
                val checkpoint = {
                    job?.ensureActive()
                    if (request == DrawRequest.BACKGROUND && WaveformDecodePermit.pageIsWaiting) throw StepAside()
                }
                val peaks = try {
                    drawer(context, uri, checkpoint)
                } catch (_: StepAside) {
                    CallEndLog.record(context, SafeLine.of(UiLines.WAVEFORM_BACKGROUND_STEPPED_ASIDE))
                    return@withContext DrawResult.YIELDED
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // Throwable on purpose: an OutOfMemoryError on a long call degrades to a resting line rather than crashing playback.
                    AppLogger.w(TAG, "Could not draw '$displayName': ${e::class.simpleName}: ${e.message}")
                    markDrawFailed(dao, displayName)
                    if (request == DrawRequest.PAGE) pageDrawsFailed.add(key)
                    return@withContext DrawResult.FAILED
                }
                runCatching {
                    dao.upsertWaveform(
                        RecordingWaveformEntry(
                            displayName = displayName,
                            peaks = Waveform.encode(peaks),
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }.onFailure { AppLogger.w(TAG, "Could not cache the shape of '$displayName': ${it.message}") }
                DrawResult.DREW
            } finally {
                WaveformDecodePermit.release()
            }
        }

    /**
     * Decodes [uri] into its [Waveform.BUCKETS] bars **without ever holding the whole call in memory**.
     *
     * A whole-file decode costs memory proportional to length, so a long call ran the heap out and left
     * no waveform — and, because the waveform is the scrubber, nothing to seek with (issue #52). Instead
     * the file is decoded in the same bounded time-windows transcription already uses ([ChunkPlan]), and
     * each window is folded straight into a [Waveform.PeakAccumulator] by its position in time, so peak
     * memory rests on one window (~6 min) whatever the call length.
     *
     * A container that declares no duration has no timeline to place windows on, so it falls back to the
     * one-shot [Waveform.reduce]. Only short, unknown-length clips lack a duration, so the memory risk
     * the windowing removes does not apply to them.
     */
    private fun drawShape(context: Context, uri: Uri, checkpoint: () -> Unit): FloatArray {
        val length = AudioDecoder.length(context, uri)
        val totalMs = length.ms
        if (totalMs <= 0L) {
            return Waveform.reduce(AudioDecoder.decodeToMono16k(context, uri), Waveform.BUCKETS)
        }

        val accumulator = Waveform.PeakAccumulator(Waveform.BUCKETS, totalMs)
        if (!length.declared) {
            // No declared length: the file cannot be sought, so it is walked once in windows instead of being cut by
            // seeking (C122). Still one window in memory at a time; the length only places the bars.
            AudioDecoder.decodeWindows(context, uri, overlapMs = 0L) { window ->
                checkpoint()
                accumulator.add(window.audio, window.audio.size, window.chunk.decodeFromMs, AudioDecoder.TARGET_SAMPLE_RATE)
            }
            return accumulator.peaks()
        }
        // No run-up: the waveform needs no whisper-style continuity, only full coverage. overlapMs = 0
        // keeps the windows contiguous (a seek-to-sync may still start a shade early, which the
        // time-indexed accumulator folds in harmlessly).
        ChunkPlan.plan(totalMs, overlapMs = 0L).forEach { chunk ->
            checkpoint()
            val range = AudioDecoder.decodeRange(context, uri, chunk.decodeFromMs, chunk.endMs)
            accumulator.add(range.audio, range.audio.size, range.startMs, AudioDecoder.TARGET_SAMPLE_RATE)
        }
        return accumulator.peaks()
    }

    /** Whether a shape is already cached for [displayName]; one indexed lookup, so callers can skip queueing a draw (R40). */
    suspend fun hasWaveform(context: Context, displayName: String): Boolean =
        runCatching { dao(context).waveform(displayName) != null }.getOrDefault(false)

    /**
     * Computes and caches the shape now, so opening the recording later has nothing to wait for.
     *
     * Called when a call finishes. Reading the audio is the slow part — about twelve seconds for a
     * ninety-minute call — and doing it here spends that on a phone that has just come off a call
     * rather than on a user who has just tapped a recording and is looking at the screen.
     *
     * Skips anything already cached, so it costs nothing when called twice. Says how it ended, so the worker can try again when a
     * page held the decode.
     */
    suspend fun precomputeWaveform(context: Context, displayName: String, uri: Uri): DrawResult {
        val result = try {
            draw(context, displayName, uri, DrawRequest.BACKGROUND)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "Could not pre-draw '$displayName': ${e.message}")
            return DrawResult.FAILED
        }
        if (result == DrawResult.DREW) AppLogger.i(TAG, "Drew '$displayName' ahead of time")
        return result
    }

    /**
     * Leaves a failed-draw marker (a row with empty peaks and the time) so the background pre-draw does
     * not decode the same unreadable or too-long file again on every Home refresh (R39). The background
     * pre-draw honours it. Opening the recording draws anyway (a good draw replaces the marker), except for a file whose page draw
     * already failed in this process (G11-C §4.1).
     */
    private suspend fun markDrawFailed(dao: RecordingNoteDao,displayName: String) {
        runCatching {
            // Never over a good shape: a failed re-draw must not wipe bars that already work.
            if (dao.waveform(displayName)?.isNotBlank() == true) return
            dao.upsertWaveform(RecordingWaveformEntry(displayName, "", System.currentTimeMillis()))
        }.onFailure { AppLogger.w(TAG, "Could not remember the failed draw of '$displayName': ${it.message}") }
    }

    /**
     * Whether the background pre-draw has nothing to do: a shape is cached, or a draw failed less than
     * [DRAW_RETRY_AFTER_MS] ago. A marker older than that is retried once (the file may have been
     * finished, or the phone had no memory to spare). A marker from the future (clock change) is retried.
     */
    internal fun isPredrawSettled(cachedPeaks: String?, updatedAt: Long?, now: Long): Boolean {
        if (cachedPeaks == null) return false
        if (cachedPeaks.isNotBlank()) return true
        val age = now - (updatedAt ?: return false)
        return age in 0 until DRAW_RETRY_AFTER_MS
    }

    /**
     * Removes both when a recording goes.
     *
     * The note matters here for the same reason the transcript does: it is about a private call, and
     * leaving it behind would keep a written record of a conversation the user deleted.
     */
    suspend fun deleteFor(context: Context, displayName: String) {
        if (!TranscriptDatabase.exists(context)) return
        val dao = dao(context)
        runCatching {
            dao.deleteNote(displayName)
            dao.deleteWaveform(displayName)
        }.onFailure { AppLogger.w(TAG, "Could not clear extras for '$displayName': ${it.message}") }
    }
}
