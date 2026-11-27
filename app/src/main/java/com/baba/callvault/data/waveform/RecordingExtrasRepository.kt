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
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.Dispatchers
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

    /**
     * The recording's drawn shape, computing and caching it the first time.
     *
     * Decoding is the expensive part — about twelve seconds for a ninety-minute call — so it happens
     * once and the result is stored. Returns empty when the audio cannot be read, which the drawing
     * treats as "no waveform" rather than as an error worth interrupting playback for.
     */
    suspend fun waveform(context: Context, displayName: String, uri: Uri): FloatArray =
        withContext(Dispatchers.IO) {
            val dao = dao(context)

            dao.waveform(displayName)?.let { cached ->
                val peaks = Waveform.decode(cached)
                if (peaks.isNotEmpty()) return@withContext peaks
            }

            val peaks = runCatching {
                drawShape(context, uri)
            }.getOrElse {
                // runCatching also catches OutOfMemoryError, which is the whole point on a long call:
                // the streamed path below is meant to keep this from ever firing, but if a device is
                // genuinely out of memory the drawing degrades to a resting line rather than crashing
                // playback. Named plainly so a future log reads as a cause, not a mystery.
                AppLogger.w(TAG, "Could not draw '$displayName': ${it::class.simpleName}: ${it.message}")
                markDrawFailed(dao, displayName)
                return@withContext FloatArray(0)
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

            peaks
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
    private fun drawShape(context: Context, uri: Uri): FloatArray {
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
                accumulator.add(window.audio, window.audio.size, window.chunk.decodeFromMs, AudioDecoder.TARGET_SAMPLE_RATE)
            }
            return accumulator.peaks()
        }
        // No run-up: the waveform needs no whisper-style continuity, only full coverage. overlapMs = 0
        // keeps the windows contiguous (a seek-to-sync may still start a shade early, which the
        // time-indexed accumulator folds in harmlessly).
        ChunkPlan.plan(totalMs, overlapMs = 0L).forEach { chunk ->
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
     * Skips anything already cached, so it costs nothing when called twice.
     */
    suspend fun precomputeWaveform(context: Context, displayName: String, uri: Uri) {
        runCatching {
            val dao = dao(context)
            if (isPredrawSettled(dao.waveform(displayName), dao.waveformUpdatedAt(displayName), System.currentTimeMillis())) {
                return
            }
            waveform(context, displayName, uri)
            AppLogger.i(TAG, "Drew '$displayName' ahead of time")
        }.onFailure { AppLogger.w(TAG, "Could not pre-draw '$displayName': ${it.message}") }
    }

    /**
     * Leaves a failed-draw marker (a row with empty peaks and the time) so the background pre-draw does
     * not decode the same unreadable or too-long file again on every Home refresh (R39). Only the pre-draw
     * honours it: opening the recording still tries to draw, and a good draw replaces the marker.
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
