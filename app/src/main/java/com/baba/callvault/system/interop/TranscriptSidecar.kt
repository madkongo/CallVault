/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.interop

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import android.content.Context
import android.net.Uri
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.transcripts.LibraryText
import com.baba.callvault.data.transcripts.export.ExportLabels
import com.baba.callvault.data.transcripts.export.TranscriptExport
import com.baba.callvault.data.transcripts.export.TranscriptFormat
import com.baba.callvault.data.waveform.RecordingExtrasRepository
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.CloudCopyPolicy
import com.baba.callvault.system.storage.FolderOverlap
import com.baba.callvault.system.storage.StorageRouter
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/**
 * Writes a recording's transcript + notes (+ summary) as a `.md` file beside the audio, in the user's
 * recording folder, so copying the folder to a PC carries the text along with the audio.
 *
 * Opt-in and off by default ([AppPreferences.isWriteTranscriptSidecarEnabled]): it puts a second file
 * in the user's folder, and writing transcripts out is a privacy choice, so it waits to be asked.
 *
 * The sidecar is named like the audio with a `.md` extension (`call_in_….ogg` → `call_in_….md`), reusing
 * the app's own transcript renderer, so the file reads exactly like the on-screen transcript/notes. It is
 * rewritten when a transcript completes or a note is saved, removed when the recording is deleted (see
 * [com.baba.callvault.data.recordings.RecordingsRepository.deleteRecording]), and never throws — a backup
 * convenience must not turn a successful recording into a failed one.
 */
object TranscriptSidecar {

    private const val TAG = "CV:TranscriptSidecar"
    private val FORMAT = TranscriptFormat.MARKDOWN

    /** The audio file's name with its extension replaced by the sidecar's (`.md`). */
    fun sidecarNameFor(audioName: String): String =
        audioName.substringBeforeLast('.', audioName) + "." + FORMAT.extension

    /**
     * What [applyFor] did (G11-A, N2-108; the names were decided in the brief check):
     * - [WROTE]: the `.md` holds the current text: written or replaced with the setting on, or an EXISTING file replaced with the
     *   setting off so a deleted part leaves it (the design's REWROTE);
     * - [CLEARED]: no `.md` holds text for this recording, from a positive listing: an existing file was deleted because
     *   there is nothing left, or none was there and there is nothing to write;
     * - [SKIPPED_BY_SETTING]: nothing was written and nothing needed clearing: the setting is off and no file exists (a file is
     *   never created with the setting off), the name is itself a sidecar, there is no recording folder, or the recording
     *   is positively gone so no new file may be created beside deleted audio (L4);
     * - [FAILED_KEPT]: a listing, read, write or delete failed on either side (device or Drive). Whatever file was there is
     *   kept as it was and may still hold old text; the caller keeps the work pending or tells the user. Never "no file".
     * - [STOOD_DOWN] (r4): nothing was decided: the marks are not settled (the work was handed to the check worker as a
     *   durable to-do), or the folders or the target changed while it ran. Never "done": the worker keeps its to-do on it.
     */
    enum class SidecarApply { WROTE, CLEARED, SKIPPED_BY_SETTING, FAILED_KEPT, STOOD_DOWN }

    /** The provider calls. A seam for tests; always [SidecarFiles.Saf] in the app. */
    @androidx.annotation.VisibleForTesting
    internal var files: SidecarFiles = SidecarFiles.Saf

    /**
     * Brings the `.md` beside [displayName]'s audio, and its Drive copy, in line with what Room holds now (§2.3's table):
     *
     * | setting | `.md` (positively listed) | text in Room | action |
     * |---|---|---|---|
     * | on | any | some | write or replace: WROTE |
     * | any | present | none | delete: CLEARED |
     * | off | present | some | replace the existing file only: WROTE |
     * | off | absent | any | nothing: SKIPPED_BY_SETTING |
     * | on | absent | none | nothing: CLEARED |
     * | any | listing failed | any | FAILED_KEPT (never "no file") |
     *
     * A NEW file is created only while the catalog row or the transcript row reads present (L4), so a sidecar that starts
     * just before a full delete cannot leave a `.md` beside deleted audio. [drive] false keeps it to the device (the
     * backfill, which must not list Drive once per recording). Never throws except CancellationException.
     *
     * [index] is a listing of the recording folder made once for a pass over many recordings; it is kept up to date here.
     * [driveIndex] is the same for the Drive folder (G11-A2's clean-up worker lists each side once per run); it is used only
     * while it is a listing of the Drive folder set now.
     */
    suspend fun applyFor(
        context: Context,
        displayName: String,
        settingOn: Boolean = AppPreferences(context).isWriteTranscriptSidecarEnabled(),
        index: FolderIndex? = null,
        drive: Boolean = true,
        driveIndex: FolderIndex? = null,
    ): SidecarApply = withContext(Dispatchers.IO) {
        // One run per name at a time (review M2): the last run to start reads Room after the last commit, so a refresh that
        // read the text before a text delete can never write it back after the delete's own run.
        lockFor(displayName).withLock { applyLocked(context, displayName, settingOn, index, drive, driveIndex) }
    }

    private val locks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    private fun lockFor(displayName: String): Mutex = locks.getOrPut(displayName) { Mutex() }

    private suspend fun applyLocked(
        context: Context, displayName: String, settingOn: Boolean, index: FolderIndex?, drive: Boolean, driveIndex: FolderIndex?,
    ): SidecarApply {
        val folders = SidecarMarks.foldersNow(context)
        val result = applyFolders(context, displayName, settingOn, index, drive, driveIndex)
        // The folders or the target changed while this ran: what it did proves nothing about the new ones (r4).
        return if (result != SidecarApply.STOOD_DOWN && SidecarMarks.foldersNow(context) != folders) SidecarApply.STOOD_DOWN else result
    }

    /** A test seam: runs right after the skipped to-do is recorded, where a finishing check run can settle the mark. */
    @androidx.annotation.VisibleForTesting
    internal var afterTodoRecorded: () -> Unit = {}

    private suspend fun applyFolders(
        context: Context, displayName: String, settingOn: Boolean, index: FolderIndex?, drive: Boolean, driveIndex: FolderIndex?,
    ): SidecarApply {
        if (isSidecarName(displayName)) return SidecarApply.SKIPPED_BY_SETTING
        val prefs = AppPreferences(context)
        val folderUri = index?.folder ?: prefs.getRecordingFolderUri()
        if (folderUri == null) {
            if (settingOn) AppLogger.w(TAG, "No recording folder; no transcript sidecar is written.")
            return SidecarApply.SKIPPED_BY_SETTING
        }
        val name = sidecarNameFor(displayName)
        // With the setting off, a recording no `.md` can exist for costs nothing (R43): no listing on the save path.
        if (!settingOn && index == null) {
            when (SidecarMarks.markOf(context, name)) {
                SidecarMarks.Mark.NONE -> return SidecarApply.SKIPPED_BY_SETTING
                SidecarMarks.Mark.UNKNOWN -> {
                    // A durable to-do BEFORE this returns (r3): the check worker owns the work from here and clears it only
                    // after this name's own run succeeded.
                    if (!SidecarMarks.noteSkipped(context, displayName)) CallEndLog.record(context, SafeLine.of(SystemLines.TS_TODO_NOT_RECORDED))
                    SidecarMarks.scheduleCheck(context)
                    afterTodoRecorded()
                    // A check run that finished while the to-do was being written has already settled the mark: read it again, or
                    // this save would wait for the next app start (R5-L1). Still unknown stays stood down.
                    return when (SidecarMarks.markOf(context, name)) {
                        SidecarMarks.Mark.UNKNOWN -> SidecarApply.STOOD_DOWN
                        SidecarMarks.Mark.NONE -> SidecarApply.SKIPPED_BY_SETTING
                        SidecarMarks.Mark.MAY_EXIST -> applyFolders(context, displayName, settingOn, null, drive, driveIndex)
                    }
                }
                SidecarMarks.Mark.MAY_EXIST -> Unit
            }
        }
        val content = runCatchingSuspend { buildContent(context, displayName) }.getOrElse {
            CallEndLog.record(context, SafeLine.of(SystemLines.TS_CONTENT_UNREAD, Arg.cls(it)))
            return SidecarApply.FAILED_KEPT
        }?.takeIf { it.isNotBlank() }
        val local = applyLocal(context, displayName, folderUri, name, content, settingOn, index)
        val remote = if (drive) applyDrive(context, displayName, name, content, settingOn, local, driveIndex) else DriveSide.NOT_CONFIGURED
        if (local == SidecarApply.FAILED_KEPT || remote == DriveSide.FAILED) {
            CallEndLog.record(context, SafeLine.of(SystemLines.TS_NOT_UP_TO_DATE, Arg.code(local), Arg.code(remote)))
            return SidecarApply.FAILED_KEPT
        }
        if (local == SidecarApply.WROTE || remote == DriveSide.REPLACED) SidecarMarks.markMayExist(context, name)
        // Positively no file on any side: later saves with the setting off cost nothing.
        val noLocal = local == SidecarApply.CLEARED || local == SidecarApply.SKIPPED_BY_SETTING
        if (drive && noLocal && remote in setOf(DriveSide.NOT_CONFIGURED, DriveSide.DELETED, DriveSide.ABSENT)) SidecarMarks.markNone(context, name)
        return local
    }

    /** What the Drive side did. */
    internal enum class DriveSide { NOT_CONFIGURED, NOT_CHECKED, ROUTED, REPLACED, DELETED, ABSENT, FAILED }

    private suspend fun applyLocal(
        context: Context, displayName: String, folder: Uri, name: String, content: String?, settingOn: Boolean, index: FolderIndex?,
    ): SidecarApply {
        val listing = index?.snapshot() ?: files.list(context, folder) ?: return SidecarApply.FAILED_KEPT
        val existing = listing[name]
        if (existing == null) {
            if (!settingOn) return SidecarApply.SKIPPED_BY_SETTING // never create a file with the setting off
            if (content == null) return SidecarApply.CLEARED // positively listed: no file holds text
            return createLocal(context, displayName, folder, name, content, index)
        }
        if (content == null) {
            if (!files.delete(context, existing)) return SidecarApply.FAILED_KEPT
            index?.remove(name)
            AppLogger.d(TAG, "Removed an emptied transcript sidecar.")
            return SidecarApply.CLEARED
        }
        // Replaced in place, setting on or off: with it off, an existing file still loses the deleted part (R2-M4).
        return if (files.write(context, existing, content.toByteArray())) SidecarApply.WROTE else SidecarApply.FAILED_KEPT
    }

    /** A new file, only while the recording reads present (L4). An unread presence is UNKNOWN: nothing is created, FAILED_KEPT. */
    private suspend fun createLocal(context: Context, displayName: String, folder: Uri, name: String, content: String, index: FolderIndex?): SidecarApply {
        when (recordingPresence(context, displayName)) {
            false -> return SidecarApply.SKIPPED_BY_SETTING
            // No file exists, so none holds old text: nothing is created, and this is not a "kept file" (review L2).
            null -> {
                CallEndLog.record(context, SafeLine.of(SystemLines.TS_PRESENCE_UNREAD))
                return SidecarApply.SKIPPED_BY_SETTING
            }
            true -> Unit
        }
        // On record BEFORE the file exists, so a crash in between leaves "may exist", never "none".
        if (!SidecarMarks.markMayExist(context, name)) return SidecarApply.FAILED_KEPT
        val uri = files.create(context, folder, FORMAT.mimeType, name) ?: return SidecarApply.FAILED_KEPT
        index?.put(name, uri)
        if (!files.write(context, uri, content.toByteArray())) return SidecarApply.FAILED_KEPT
        AppLogger.i(TAG, "Wrote a transcript sidecar.")
        return SidecarApply.WROTE
    }

    /** True when the catalog row or the transcript row reads present; false when both read absent; null when a read failed. */
    private suspend fun recordingPresence(context: Context, displayName: String): Boolean? {
        val inCatalog = RecordingCatalog.contains(context, displayName)
        if (inCatalog == true) return true
        val transcript = if (!TranscriptDatabase.exists(context)) false
        else runCatchingSuspend { TranscriptDatabase.get(context).transcriptDao().findTranscript(displayName) != null }.getOrNull()
        if (transcript == true) return true
        return if (inCatalog == false && transcript == false) false else null
    }

    /**
     * The Drive side, when a Drive folder is set and the target is not LOCAL. With the setting on, a written file is routed
     * the way the transcript step always did (IMMEDIATE copies now; DAILY/WEEKLY's sweep copies the changed file). With the
     * setting off a Drive `.md` is only ever replaced or deleted, never created (R3-M3). A cleared text deletes the Drive file.
     */
    private fun applyDrive(
        context: Context, displayName: String, name: String, content: String?, settingOn: Boolean, local: SidecarApply, driveIndex: FolderIndex?,
    ): DriveSide {
        if (local == SidecarApply.FAILED_KEPT || local == SidecarApply.SKIPPED_BY_SETTING && settingOn) return DriveSide.NOT_CHECKED
        val prefs = AppPreferences(context)
        val driveFolder = prefs.getDriveFolderUri() ?: return DriveSide.NOT_CONFIGURED
        if (prefs.getStorageTarget() == StorageTarget.LOCAL) return DriveSide.NOT_CONFIGURED
        if (!CloudCopyPolicy.mayGoToCloud(displayName)) return DriveSide.NOT_CONFIGURED
        if (FolderOverlap.overlaps(prefs.getRecordingFolderUri(), driveFolder)) return DriveSide.NOT_CONFIGURED
        if (settingOn && content != null) {
            SidecarMarks.markMayExist(context, name)
            return runCatching { StorageRouter.routeSidecar(context, displayName, name, FORMAT.mimeType); DriveSide.ROUTED }
                .getOrElse { AppLogger.w(TAG, "Could not route the transcript sidecar to Drive: ${it.javaClass.simpleName}"); DriveSide.FAILED }
        }
        val listing = driveIndex?.takeIf { it.folder == driveFolder }?.snapshot() ?: files.list(context, driveFolder) ?: return DriveSide.FAILED
        val existing = listing[name] ?: return DriveSide.ABSENT
        return if (content == null) {
            if (files.delete(context, existing)) DriveSide.DELETED.also { driveIndex?.remove(name) } else DriveSide.FAILED
        } else {
            if (files.write(context, existing, content.toByteArray())) DriveSide.REPLACED else DriveSide.FAILED
        }
    }

    /**
     * Brings the sidecar up to date after something it mirrors changed (a summary was stored, a text deleted), device and
     * Drive, through [applyFor]. One entry point so each path that changes the text does not re-learn that (review C112).
     * NonCancellable, so a stopping worker still leaves the file matching the database. Never throws.
     */
    suspend fun refresh(context: Context, displayName: String): SidecarApply =
        // IO as well: callers include UI code on the main thread, and the folder calls below are SAF round trips.
        withContext(Dispatchers.IO + NonCancellable) { applyFor(context, displayName) }

    /** True for a name that is itself a sidecar, so the backfill never treats it as a recording. */
    fun isSidecarName(name: String): Boolean = name.endsWith("." + FORMAT.extension, ignoreCase = true)

    /**
     * Best-effort pass to write a sidecar for every recording that has a transcript or a note — used when
     * the setting is first turned on, so existing text is backed up too. No-op when the setting is off.
     *
     * @return false when the recording folder could not be listed, so the worker retries later; true otherwise.
     */
    suspend fun backfillAll(context: Context): Boolean {
        val prefs = AppPreferences(context)
        if (!prefs.isWriteTranscriptSidecarEnabled()) return true
        val folder = prefs.getRecordingFolderUri() ?: return true
        return runCatchingSuspend {
            // One listing of the folder for the whole pass, instead of one per recording. A failed listing is not "no files":
            // the pass waits for a retry rather than writing blind.
            val listing = files.list(context, folder)
            if (listing == null) {
                CallEndLog.record(context, SafeLine.of(SystemLines.TS_BACKFILL_FOLDER_UNREAD))
                return@runCatchingSuspend false
            }
            val index = FolderIndex(folder, listing)
            // A superseded 2.5.1 original (G02-E2) keeps its old sidecar as it is.
            (com.baba.callvault.data.recordings.SupersededOriginals.withoutOrNull(context, RecordingCatalog.all(context)) { it.displayName } ?: emptyList()).forEach { entry ->
                if (isSidecarName(entry.displayName)) return@forEach
                // Device only: a Drive listing per recording would cost minutes on a big library; the sweep copies the files.
                applyFor(context, entry.displayName, settingOn = true, index = index, drive = false)
                yield()
            }
            AppLogger.i(TAG, "Transcript sidecar backfill finished.")
            true
        }.getOrElse {
            AppLogger.w(TAG, "Transcript sidecar backfill failed: ${it.javaClass.simpleName}")
            false
        }
    }

    /**
     * The folder's files by name, listed once. A pass over thousands of recordings cannot list the folder per recording
     * (BabApps item 6). Built only from a POSITIVE listing ([SidecarFiles.list] not null).
     */
    class FolderIndex(val folder: Uri, files: Map<String, Uri>) {
        private val byName = HashMap(files)
        fun remove(name: String): Uri? = byName.remove(name)
        fun put(name: String, uri: Uri) { byName[name] = uri }
        fun contains(name: String): Boolean = name in byName
        internal fun snapshot(): Map<String, Uri> = HashMap(byName)
    }

    /** The rendered transcript + notes (+ summary), or null when the recording has none of them. */
    private suspend fun buildContent(context: Context, displayName: String): String? {
        val title = displayName.substringBeforeLast('.', displayName)
        val labels = labelsFor(context)
        // exportDocument already folds in the note (and summary) when a transcript or summary exists.
        val doc = LibraryText.exportDocument(context, displayName, title, speakerNames = null)
        // A QUEUED/empty transcript row has no words and no summary: that is "nothing", not a title-only file.
        if (doc != null && (doc.segments.isNotEmpty() || doc.summary != null)) return TranscriptExport.render(FORMAT, doc, labels).takeIf { it.isNotBlank() }
        // Note-only recording (no transcript, no summary): still worth a small notes file.
        val note = RecordingExtrasRepository.note(context, displayName).first()
        if (note.isBlank()) return null
        return buildString {
            append("# ").append(title).append("\n\n")
            append("## ").append(labels.notes).append("\n\n")
            append(note).append("\n")
        }
    }

    /** The same export headings [com.baba.callvault.ui.common.rememberExportLabels] builds, but off the UI thread. */
    private fun labelsFor(context: Context): ExportLabels = ExportLabels(
        summary = context.getString(R.string.summary_card_title),
        notes = context.getString(R.string.playback_note_title),
        transcript = context.getString(R.string.export_heading_transcript),
        keyPoints = context.getString(R.string.summary_card_key_points),
        decisions = context.getString(R.string.summary_card_decisions),
        actionItems = context.getString(R.string.summary_card_actions),
        keyFacts = context.getString(R.string.summary_card_facts),
        language = context.getString(R.string.transcription_language_label),
        model = context.getString(R.string.transcription_model_label),
    )
}
