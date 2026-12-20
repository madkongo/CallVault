/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import android.content.Context
import com.baba.callvault.data.merge.HiddenMergeParts
import com.baba.callvault.data.trash.TextTrash
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.waveform.RecordingExtrasRepository
import com.baba.callvault.summary.SummaryStoreFailures
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.transcription.RunStore
import com.baba.callvault.transcription.TranscriptionControl
import com.baba.callvault.services.playback.PlaybackLevels
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TextTrashLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Deletes everything attached to a recording when the recording goes away — its transcript, the note
 * the user wrote about it, and the summary a model wrote from it.
 *
 * Transcripts live in their own database ([TranscriptDatabase]) because the recordings catalog is a
 * destructible cache, which means a cross-database `ON DELETE CASCADE` is not available. This object
 * *is* the cascade, and it is called from [com.baba.callvault.data.recordings.RecordingCatalog] at
 * every point a catalog row is dropped.
 *
 * Getting this wrong is a privacy defect rather than an untidiness: the app would report a recording
 * as deleted while keeping a searchable transcript of the conversation, which is more exposing than
 * the audio it replaced.
 */
object TranscriptCascade {

    private const val TAG = "CV:TranscriptCascade"

    /**
     * Removes the transcripts (and their search rows), the notes, the cached shapes and the
     * summaries for [displayNames].
     *
     * The note matters here as much as the transcript: it is the user's own account of a private
     * call, so leaving it behind would keep a written record of a conversation they deleted. The
     * summary is the same defect wearing a machine's handwriting — it is a readable account of the
     * call, and an orphaned one would outlive the audio and the transcript both.
     *
     * Never throws: a failure here must not turn a working delete into a failed one. It is also a
     * no-op before the first transcription, so deleting a recording on a device that has never used
     * the feature does not create a database.
     *
     * Returns true when every piece of the call's data that this removes is gone (or there was nothing to remove), false when a
     * step failed (each is logged) or the starred check could not be read. A caller that journals the delete (the trash's empty)
     * keeps its journal on false so the step is run again; the other callers keep today's behaviour and ignore it.
     */
    suspend fun deleteFor(context: Context, requested: Collection<String>, reason: CascadeReason): Boolean {
        if (requested.isEmpty()) return true
        // A merged recording holds its parts' data, hidden, for un-merge (N2). Deleting it for good takes that too.
        val expanded = HiddenMergeParts.withHiddenPartsOf(context, requested) ?: return false
        // The clean-up never takes a star's data: starred calls are protected before they get here, and this is the last
        // line if one slips through (BabApps #431).
        val displayNames = if (reason == CascadeReason.RETENTION_DELETE) withoutMarked(context, expanded) ?: return false else expanded
        if (displayNames.isEmpty()) return true

        // Before anything is removed, and before the early return below: a recording can be deleted
        // while it is being transcribed, and whisper would otherwise grind on for minutes producing
        // a transcript of a call that no longer exists — holding the one transcription thread, so
        // everything queued behind it waits for a result that is thrown away (mirror176, issue #35).
        // The runner treats an abort as "no result": it removes the row and moves on to the next
        // recording, which is exactly the behaviour wanted here.
        // Only THESE recordings' runs, waiting or decoding, every kind, and only their queued work
        // (G10 §2.4, §2.7): a waiting tap's delete never aborts another recording's decode.
        TranscriptionControl.cancelFor(context, displayNames, TranscriptionControl.Scope.RECORDING)

        displayNames.forEach { TranscribeAgainBackup.clear(context, it) }
        // A count of failed summary stores belongs to the name's summary: a later recording that reuses the name starts at zero
        // (not at a count that would end its generation early). Before the database check: the count lives in its own prefs.
        runCatchingSuspend { withContext(Dispatchers.IO) { SummaryStoreFailures.clear(context, displayNames) } }
            .onFailure { AppLogger.w(TAG, "Could not clear the summary store-failure counts: ${it.javaClass.simpleName}") }
        // The recording's playback volume (#689) lives in its own prefs too, so it goes before the database check as well.
        runCatchingSuspend { withContext(Dispatchers.IO) { PlaybackLevels.clear(context, displayNames) } }
            .onFailure { AppLogger.w(TAG, "Could not clear the playback levels: ${it.javaClass.simpleName}") }
        if (!TranscriptDatabase.exists(context)) return true

        // Every data step's result; a failed one makes the whole cascade "not done" (review H1: never reported as gone).
        var allGone = true
        fun Result<*>.counted(): Result<*> = also { if (it.isFailure) allGone = false }

        runCatchingSuspend {
            val dao = TranscriptDatabase.get(context).transcriptDao()
            displayNames.forEach { dao.deleteFor(it) }
        }.counted().onFailure {
            AppLogger.w(TAG, "Failed to delete transcripts for ${displayNames.size} recording(s): ${it.message}")
        }

        // The deleted names' verify marks go with their rows; every other pending verify is re-checked now (G10 §2.2 step 4).
        runCatchingSuspend {
            val marks = TranscriptDatabase.get(context).verifyPendingDao()
            displayNames.forEach { marks.deleteFor(it) }
            RunStore.settlePending(context)
        }.onFailure {
            AppLogger.w(TAG, "Failed to settle pending transcript checks: ${it.javaClass.simpleName}")
        }

        runCatchingSuspend {
            displayNames.forEach { RecordingExtrasRepository.deleteFor(context, it) }
        }.counted().onFailure {
            // Names are logged; note and transcript text never are.
            AppLogger.w(TAG, "Failed to delete notes for ${displayNames.size} recording(s): ${it.message}")
        }

        runCatchingSuspend {
            val dao = TranscriptDatabase.get(context).speakerTurnsDao()
            displayNames.forEach { dao.deleteFor(it) }
        }.counted().onFailure {
            AppLogger.w(TAG, "Failed to delete speaker turns for ${displayNames.size} recording(s): ${it.message}")
        }

        runCatchingSuspend {
            val dao = TranscriptDatabase.get(context).summaryDao()
            displayNames.forEach { dao.deleteFor(it) }
        }.counted().onFailure {
            // As above: the summary is an account of a private call and is never logged.
            AppLogger.w(TAG, "Failed to delete summaries for ${displayNames.size} recording(s): ${it.message}")
        }

        runCatchingSuspend {
            val dao = TranscriptDatabase.get(context).tagDao()
            displayNames.forEach { dao.deleteFor(it) }
        }.counted().onFailure {
            // A tag is short, but it is the user's own word for what a call was about — an orphaned
            // `lawyer` or `hospital` is a readable record of a conversation they deleted, and it
            // would go on appearing in the filter row afterwards. Never logged, for that reason.
            AppLogger.w(TAG, "Failed to delete tags for ${displayNames.size} recording(s): ${it.message}")
        }

        runCatchingSuspend {
            val dao = TranscriptDatabase.get(context).favouriteDao()
            displayNames.forEach { dao.deleteFor(it) }
        }.counted().onFailure {
            // Left behind, a star would silently re-attach itself to the next recording to reuse the
            // name, exempting a call the user never protected from the sweeps.
            AppLogger.w(TAG, "Failed to delete stars for ${displayNames.size} recording(s): ${it.message}")
        }

        runCatchingSuspend {
            val dao = TranscriptDatabase.get(context).labelDao()
            displayNames.forEach { dao.deleteFor(it) }
        }.counted().onFailure {
            // The label is the contact name and date of a call the user deleted; kept, the database
            // would still say who they spoke to and when (R48). Never logged, for that reason.
            AppLogger.w(TAG, "Failed to delete labels for ${displayNames.size} recording(s): ${it.message}")
        }

        runCatchingSuspend {
            val dao = TranscriptDatabase.get(context).flagDao()
            displayNames.forEach { dao.deleteFor(it) }
        }.counted().onFailure {
            // Orphaned marks would reattach to the next recording to reuse the name, putting the
            // user's bookmarks on a call they were never made in.
            AppLogger.w(TAG, "Failed to delete marks for ${displayNames.size} recording(s): ${it.message}")
        }

        runCatchingSuspend {
            // The lasting "the user deleted this transcript" mark (#475) is never pruned, so it goes with its recording; left behind
            // it would keep every automatic run off a later recording that reuses the name (review r2 L2). Stamps and sidecar
            // marks stay by design (§2.3: the stamp until its prune, the sidecar mark until the worker finds no file).
            val dao = TranscriptDatabase.get(context).textDeleteDao()
            displayNames.forEach { dao.clearUserDeleted(it) }
        }.counted().onFailure {
            AppLogger.w(TAG, "Failed to clear the deleted-by-user marks for ${displayNames.size} recording(s): ${it.javaClass.simpleName}")
        }

        // F14 (#539): text the user put in the trash is still a private account of the call; it goes with the recording. Not on
        // a merge retire (review M1): the trash promised its keep days, so the text stays to expire, restorable only if the name
        // is back in the library (an un-merge); TextTrash.restore refuses it otherwise.
        if (reason != CascadeReason.MERGE_RETIRE_AFTER_CARRY) runCatchingSuspend { TextTrash.forgetFor(TranscriptDatabase.get(context), displayNames) }
            .also { if (it.isFailure) allGone = false }
            .onSuccess { removed -> if (removed > 0) CallEndLog.record(context, SafeLine.of(TextTrashLines.TEXT_TRASH_CASCADE_REMOVED, Arg.count(removed))) }
            .onFailure { CallEndLog.record(context, SafeLine.of(TextTrashLines.TEXT_TRASH_CASCADE_FAILED, Arg.count(displayNames.size), Arg.cls(it))) }

        runCatchingSuspend {
            val dao = TranscriptDatabase.get(context).userSyncDao()
            displayNames.forEach { dao.deleteFor(it) }
        }.counted().onFailure {
            AppLogger.w(TAG, "Failed to delete the sidecar ledger for ${displayNames.size} recording(s): ${it.message}")
        }
        return allGone
    }

    /**
     * [names] minus the marked ones: starred, or in a collection (any tag, #690 D27). A failed read (null) keeps nothing from being
     * deleted: the whole batch is spared.
     */
    private suspend fun withoutMarked(context: Context, names: List<String>): List<String>? {
        if (!TranscriptDatabase.exists(context)) return names
        return runCatchingSuspend {
            val db = TranscriptDatabase.get(context)
            val kept = names.filterNot { db.favouriteDao().isFavourite(it) || db.tagDao().hasAny(it) }
            if (kept.size != names.size) AppLogger.w(TAG, "The clean-up asked to cascade ${names.size - kept.size} marked (starred or collected) recording(s); their data is kept")
            kept
        }.getOrElse {
            AppLogger.w(TAG, "Could not tell which recordings are starred; the clean-up cascades nothing this time: ${it.message}")
            null
        }
    }
}
