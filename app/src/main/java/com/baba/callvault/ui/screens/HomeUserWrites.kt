/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.content.Context
import com.baba.callvault.R
import com.baba.callvault.data.UserWrites
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.transcripts.LibraryRowActions
import com.baba.callvault.data.transcripts.TranscriptRepository
import com.baba.callvault.summary.SummaryControl
import com.baba.callvault.system.interop.TranscriptSidecar
import com.baba.callvault.transcription.TranscriptionControl
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The Home screen's user-data writes, on [UserWrites] instead of the composition's scope (G11-A, CH12): recreation
 * cancels `rememberCoroutineScope()`, and with it a note, tag or text delete launched from the screen. HomeScreen only
 * calls out to these.
 */
internal object HomeUserWrites {

    /** The document keys of the copies a page shows, recorded with each note or tag write (R2-M3). Empty without a row. */
    fun copyKeysOf(item: RecordingItem?): Set<String> =
        if (item == null) emptySet() else listOfNotNull(item.uri, item.localUri, item.driveUri).map(RecordingDeleter::keyOf).toSet()

    /** The note save for a page showing [displayName] (and [item], when the page has a recording row). Never suspends. */
    fun noteSaver(context: Context, displayName: String, item: RecordingItem?): (String) -> Unit {
        val app = context.applicationContext
        val keys = copyKeysOf(item)
        return { text -> UserWrites.note(app, displayName, text, keys) }
    }

    /** A tag or mark write about [displayName] (null: about no single recording, a tag renamed everywhere), in the FIFO. */
    fun tagWrite(context: Context, displayName: String?, item: RecordingItem?, block: suspend (Context) -> Unit) {
        val app = context.applicationContext
        UserWrites.write(app, UserWrites.Kind.TAGS, displayName, copyKeysOf(item)) { block(app) }
    }

    /**
     * The per-row text deletes until G11-A2 (one row, or a bulk selection): today's behaviour, moved onto [UserWrites].
     * - Before anything is queued (L10), non-blocking requests stop the runs that would write the text back: a Transcripts
     *   delete cancels that name's transcription and summary work (G10's `cancelFor`, scope TRANSCRIPT); a Summaries delete
     *   cancels only its summary work, never a transcription (R2-H1).
     * - Each row's Room delete is one FIFO item; the `.md` beside the audio and its Drive copy are then brought in line
     *   outside the FIFO by [TranscriptSidecar.refresh], with the setting on or off (R2-M4).
     * - A sidecar that could not be brought in line (FAILED_KEPT) is told to the user, once per batch, never only logged.
     */
    fun deleteTexts(context: Context, names: List<String>, page: LibraryRowActions.Page) {
        if (names.isEmpty()) return
        val app = context.applicationContext
        when (page) {
            LibraryRowActions.Page.Transcripts -> TranscriptionControl.cancelFor(app, names, TranscriptionControl.Scope.TRANSCRIPT)
            LibraryRowActions.Page.Summaries -> SummaryControl.cancelFor(app, names)
        }
        val told = AtomicBoolean(false)
        names.forEach { name ->
            UserWrites.write(app, UserWrites.Kind.TEXT_DELETE, name) {
                when (page) {
                    LibraryRowActions.Page.Transcripts -> TranscriptRepository.deleteRows(app, name)
                    LibraryRowActions.Page.Summaries -> TranscriptRepository.deleteSummaryRows(app, name)
                }
                UserWrites.launchDurable(UserWrites.Kind.TEXT_DELETE) {
                    val result = sidecarAfterTextDelete(app, name)
                    if (result == TranscriptSidecar.SidecarApply.FAILED_KEPT && told.compareAndSet(false, true)) {
                        UserWrites.tell(app, R.string.library_text_file_kept)
                    }
                }
            }
        }
    }

    /** The sidecar step after a text delete. A seam for tests; always [TranscriptSidecar.refresh]. */
    @androidx.annotation.VisibleForTesting
    internal var sidecarAfterTextDelete: suspend (Context, String) -> TranscriptSidecar.SidecarApply = { context, name ->
        TranscriptSidecar.refresh(context, name)
    }
}
