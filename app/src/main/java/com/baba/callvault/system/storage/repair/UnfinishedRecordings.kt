/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import android.content.Context
import com.baba.callvault.media.journal.AacJournal
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RepairLines
import com.baba.callvault.system.storage.StagingNote
import com.baba.callvault.system.storage.WaitingRecordings
import com.baba.callvault.utils.safelog.templates.RescueLines
import java.io.File

/**
 * The third raw location (brief correction 3): G02-B's FAILED_RAW_KEPT moves a raw whose encoder never finished, with its note and
 * journal, to `filesDir/unfinished_recordings/`, where neither the rescue nor the waiting publisher looks. The repair worker moves each
 * one into waiting storage as unfinished and pending, so it has one queue; nothing here publishes or deletes.
 */
object UnfinishedRecordings {
    const val DIR = "unfinished_recordings"

    /** The raws there: not notes, not journals, not note temps. */
    fun raws(dir: File?): List<File> = dir?.listFiles().orEmpty().filter {
        it.isFile && !it.name.endsWith(StagingNote.SUFFIX) && !it.name.endsWith(AacJournal.SUFFIX) && !StagingNote.isStrayNoteTemp(it)
    }

    /** Moves each named raw into waiting as pending. One without a readable note stays where it is (no name to save it under). */
    fun adoptAll(context: Context) {
        val dir = File(context.filesDir, DIR).takeIf { it.isDirectory } ?: return
        raws(dir).forEach { raw ->
            val note = StagingNote.fileFor(raw).takeIf { it.exists() }?.let { runCatching { StagingNote.decode(it.readText()) }.getOrNull() }
            if (note == null) {
                CallEndLog.record(context, SafeLine.of(RepairLines.RP_UNFINISHED_NO_NOTE, Arg.recording(raw.name)))
                return@forEach
            }
            val moved = WaitingRecordings.adopt(
                context, raw, note.fileName, note.mimeType, WaitingRecordings.Kind.UNFINISHED, finished = false, live = false,
                why = SafeLine.of(RescueLines.WAITING_WHY_ENCODER), durable = true, // the repair worker: no call waits on it
            ) ?: return@forEach
            RepairState.update(moved, mapOf(RepairState.KEY to RepairState.PENDING))
        }
    }
}
