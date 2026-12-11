/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts.export

/**
 * Which parts of a call a saved or exported file carries (G11-A, N2-085). The note is private: it reaches a file a user
 * sends on only when they tick "Include my note and tags". The `.md` beside the audio is the user's own file and carries
 * everything ([ALL]).
 *
 * | Caller | Parts |
 * |---|---|
 * | Summaries row Save | [SUMMARY_ONLY] (JSON gets `"segments": []`) |
 * | Transcripts row Save, the reading view's export | [forTranscriptPage]: transcript + summary, note and tags only when ticked |
 * | the sidecar beside the audio | [ALL] |
 */
data class ExportParts(val transcript: Boolean, val summary: Boolean, val noteAndTags: Boolean) {

    /** [document] with the parts this does not carry emptied. */
    fun applyTo(document: ExportDocument): ExportDocument = document.copy(
        segments = if (transcript) document.segments else emptyList(),
        summary = if (summary) document.summary else null,
        note = if (noteAndTags) document.note else null,
        tags = if (noteAndTags) document.tags else emptyList(),
    )

    companion object {
        val ALL = ExportParts(transcript = true, summary = true, noteAndTags = true)
        val SUMMARY_ONLY = ExportParts(transcript = false, summary = true, noteAndTags = false)

        /** A Transcripts-page save or export: the note and tags only when the user ticked them, off by default. */
        fun forTranscriptPage(includeNoteAndTags: Boolean) = ExportParts(transcript = true, summary = true, noteAndTags = includeNoteAndTags)
    }
}
