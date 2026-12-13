/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.RecordingSidecars
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.CascadeReason
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.system.storage.StagingRegister
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import java.io.File

/**
 * Undoing or finishing a merge that stopped part-way (BabApps #582, design D9): the same steps for the live run's inline rollback, the
 * resume at the next app start and Stop on the Home card. Every step acts on what the journal recorded, never on a name and a size alone.
 */
internal object MergeResume {

    /** What [rollback] did. [complete]: every document of ours is gone. [keptDoc]: a document under the name could not be proven ours. */
    data class Undo(val complete: Boolean, val keptDoc: Boolean, val refused: Boolean)

    /** Test seam for the world: the recordings folder's listing (name to document), or null when it cannot be listed. */
    internal var folderDocs: (Context) -> Map<String, Uri>? = { context ->
        AppPreferences(context).getRecordingFolderUri()?.let { folder ->
            runCatching { SafHelper.listFolder(context, folder) }.getOrNull()?.entries?.associate { it.name to it.uri }
        }
    }

    /**
     * The rollback (D9), in order: 0 the guard (every input still has a row, else nothing is touched); 1 playback stops; 2 the output's
     * manifest; 3 its row and its own copied data (never visible, D17); 4 its sidecars; 5 the `.cvpart` by `#hidden` and its register row;
     * 6 the output document by `#uri`, or by name only when its bytes match `#staging`; 7 the staging file.
     */
    suspend fun rollback(context: Context, j: RunJournal.Journal): Undo {
        val output = j.namesOf(RunJournal.Role.OUTPUT).firstOrNull() ?: j.key
        val db = RecordingDatabase.get(context)
        if (j.namesOf(RunJournal.Role.INPUT).any { db.recordingDao().findByName(it) == null }) {
            log(context, SafeLine.of(UnMergeLines.ROLLBACK_REFUSED_INPUT_GONE))
            return Undo(complete = false, keptDoc = false, refused = true)
        }
        PlaybackStopHook.beforeConsuming(context, listOf(output))
        db.mergePartDao().deleteParts(output)
        RecordingCatalog.removeName(context, output, CascadeReason.MERGE_ROLLBACK)
        runCatchingSuspend { RecordingSidecars.deleteFor(context, listOf(output)) }
        var complete = true
        val hidden = j.hidden
        if (hidden != null) {
            if (deleteByUri(context, hidden)) {
                j.publishId?.let { runCatchingSuspend { StagingRegister.of(context).remove(it, durable = false) } }
            } else {
                complete = false
            }
        }
        val staging = j.staging?.let(::File)
        var kept = false
        val uri = j.uri
        if (uri != null) {
            if (!deleteByUri(context, uri)) complete = false
        } else if (j.step >= RunJournal.Step.PUBLISHING) {
            val docs = folderDocs(context)
            val doc = docs?.get(output)
            when {
                docs == null -> kept = true
                doc == null -> Unit
                staging != null && staging.isFile && PublishedMatch.sameBytes(context, doc, staging) -> {
                    if (!SafHelper.deleteDocument(DocumentFile.fromSingleUri(context, doc), "an interrupted merge's copy")) complete = false
                }
                else -> kept = true
            }
            if (kept) log(context, SafeLine.of(UnMergeLines.MERGE_ROLLBACK_DOC_KEPT))
        }
        staging?.delete()
        return Undo(complete, kept, refused = false)
    }

    /** Forward (D9) for a journal at CATALOGUED: playback stops, then each input that still has a row is retired, if `#retire`. */
    suspend fun forward(context: Context, j: RunJournal.Journal): Set<String> {
        val inputs = j.namesOf(RunJournal.Role.INPUT)
        if (!j.retire) return emptySet()
        PlaybackStopHook.beforeConsuming(context, inputs)
        val retired = LinkedHashSet<String>()
        for (name in inputs) {
            if (MergeService.retireMergedInput(context, name, wasMerge = name in j.wasMerge)) retired += name
        }
        j.staging?.let { File(it).delete() }
        return retired
    }

    /** Deletes the document at [uri]; true when it is gone. */
    fun deleteByUri(context: Context, uri: String): Boolean =
        runCatching { SafHelper.deleteDocument(DocumentFile.fromSingleUri(context, Uri.parse(uri)), "an interrupted merge's document") }.getOrDefault(false)

    private fun log(context: Context, line: SafeLine) {
        runCatching { CallEndLog.record(context, line) }
    }

    /** One line naming how many documents a rollback kept. */
    fun rolledBackLine(undo: Undo): SafeLine = SafeLine.of(UnMergeLines.MERGE_ROLLED_BACK, Arg.count(if (undo.keptDoc) 1 else 0))
}
