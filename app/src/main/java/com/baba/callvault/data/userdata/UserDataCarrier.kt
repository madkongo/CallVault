/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.userdata

import android.content.Context
import androidx.room.withTransaction
import com.baba.callvault.data.transcripts.db.CallSummaryEntry
import com.baba.callvault.data.transcripts.db.RecordingFlagEntry
import com.baba.callvault.data.transcripts.db.RecordingNoteEntry
import com.baba.callvault.data.transcripts.db.RecordingTagEntry
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptSegmentEntry
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend

/**
 * The one step every catalog operation that changes which name owns user data goes through (BabApps #431).
 *
 * It MOVES the user's marks (star, tags, note, and a transcript, marks or summary nobody else holds) from one set of
 * names to another inside ONE transcripts.db transaction, and then marks the ledger dirty for the targets so their
 * sidecars are rewritten ([UserDataStore.markChanged]). It **never removes a star without first putting it on a
 * target**: with no target it refuses and changes nothing. A failure rolls the whole step back.
 *
 * What it carries, by plan:
 *  - [CarryPlan.MERGE] (sources are the merged parts and any merged input; target is the new merged recording): star if
 *    any source has one, the union of the tags, the notes (paragraphs not already there), a source's marks shifted by its
 *    offset, and a source's own transcript shifted by its offset when the merged recording holds none over that range.
 *    Copies only; the sources are retired by the caller afterwards.
 *  - [CarryPlan.UNMERGE] (source is the merged recording; targets are its parts): the star and the tags to every part;
 *    the note to the first part, under a heading; the transcript split by the parts' ranges and shifted to part time, only
 *    for a part with no transcript of its own; the marks by range; the summary to the first part when it has none, else
 *    into its note under the heading. The star, tags and note then leave the merged call (moved).
 */
object UserDataCarrier {

    private const val TAG = "CV:UserDataCarrier"

    private const val PARAGRAPH_BREAK = "\n\n"

    /**
     * Carries user data from [from] to [to]. True when it ran (or there was nothing to carry); false, with nothing
     * changed, when it was refused (no target) or failed. [noteHeading] titles what lands in a note on UNMERGE.
     */
    suspend fun carry(
        context: Context,
        from: List<CarrySide>,
        to: List<CarrySide>,
        plan: CarryPlan,
        noteHeading: String = "",
    ): Boolean {
        if (from.isEmpty()) return true
        if (to.isEmpty()) {
            AppLogger.w(TAG, "Refusing to carry user data with no target; nothing changed")
            return false
        }
        val db = TranscriptDatabase.get(context)
        val changed = runCatchingSuspend {
            db.withTransaction {
                val touched = when (plan) {
                    CarryPlan.MERGE -> merge(db, from, to.first())
                    CarryPlan.UNMERGE -> unMerge(db, from.first(), to, noteHeading)
                }
                // The ledger moves in the same transaction as the rows, so the sidecars are rewritten for the targets.
                UserDataStore.bump(db, touched)
                touched
            }
        }.onFailure { AppLogger.w(TAG, "Carrying user data failed and was rolled back: ${it.javaClass.simpleName}") }
            .getOrNull() ?: return false
        if (changed.isNotEmpty()) UserDataStore.requestWrite(context)
        return true
    }

    // ---- MERGE ------------------------------------------------------------------------------------------

    private suspend fun merge(db: TranscriptDatabase, from: List<CarrySide>, target: CarrySide): List<String> {
        val touched = LinkedHashSet<String>()

        if (from.any { db.favouriteDao().isFavourite(it.name) } && !db.favouriteDao().isFavourite(target.name)) {
            db.favouriteDao().add(target.name)
            touched += target.name
        }

        val have = db.tagDao().tagsFor(target.name).toSet()
        from.flatMap { db.tagDao().tagsFor(it.name) }.distinct().filterNot { it in have }.forEach { tag ->
            db.tagDao().add(RecordingTagEntry(target.name, tag))
            touched += target.name
        }

        val ownNote = db.noteDao().note(target.name)?.text
        val joined = joinParagraphs(listOfNotNull(ownNote) + from.mapNotNull { db.noteDao().note(it.name)?.text })
        if (joined.isNotBlank() && joined != ownNote) {
            db.noteDao().upsertNote(RecordingNoteEntry(target.name, joined, System.currentTimeMillis()))
            touched += target.name
        }

        val marks = from.flatMap { side -> db.flagDao().flagsFor(side.name).map { it + side.offsetMs } }
        val haveMarks = db.flagDao().flagsFor(target.name).toSet()
        val newMarks = marks.filterNot { it in haveMarks }.distinct()
        if (newMarks.isNotEmpty()) {
            db.flagDao().upsertAll(newMarks.map { RecordingFlagEntry(target.name, it) })
            touched += target.name
        }

        carryOwnTranscripts(db, from, target)?.let { touched += it }
        return touched.toList()
    }

    /**
     * A source's own transcript, shifted by where it landed, when the merged recording holds no line over its whole range
     * (its parts had none). A source with no known duration is skipped: its range cannot be told.
     */
    private suspend fun carryOwnTranscripts(db: TranscriptDatabase, from: List<CarrySide>, target: CarrySide): String? {
        var added = false
        for (side in from) {
            val duration = side.durationMs ?: continue
            val own = db.transcriptDao().segmentsFor(side.name)
            if (own.isEmpty()) continue
            val end = side.offsetMs + duration
            val existing = db.transcriptDao().segmentsFor(target.name)
            if (existing.any { it.startMs in side.offsetMs until end }) continue
            val shifted = own.map { it.copy(id = 0, displayName = target.name, startMs = it.startMs + side.offsetMs, endMs = it.endMs + side.offsetMs) }
            db.transcriptDao().replaceSegments(target.name, (existing + shifted).sortedBy { it.startMs })
            ensureTranscriptRow(db, target.name, db.transcriptDao().findTranscript(side.name))
            added = true
        }
        return if (added) target.name else null
    }

    // ---- UNMERGE ----------------------------------------------------------------------------------------

    private suspend fun unMerge(db: TranscriptDatabase, merged: CarrySide, parts: List<CarrySide>, heading: String): List<String> {
        val touched = LinkedHashSet<String>()
        val starred = db.favouriteDao().isFavourite(merged.name)
        val tags = db.tagDao().tagsFor(merged.name)
        val note = db.noteDao().note(merged.name)?.text?.takeIf { it.isNotBlank() }
        val summary = db.summaryDao().summary(merged.name)

        // The star and tags first: they are what the clean-up protects by.
        parts.forEach { part ->
            if (starred && !db.favouriteDao().isFavourite(part.name)) {
                db.favouriteDao().add(part.name)
                touched += part.name
            }
            val have = db.tagDao().tagsFor(part.name).toSet()
            tags.filterNot { it in have }.forEach { tag ->
                db.tagDao().add(RecordingTagEntry(part.name, tag))
                touched += part.name
            }
        }

        // Note and summary go to the first part.
        val first = parts.first()
        val firstNote = db.noteDao().note(first.name)?.text
        val sections = mutableListOf<String>()
        if (note != null) {
            val known = parts.flatMap { paragraphs(db.noteDao().note(it.name)?.text.orEmpty()) }.toSet()
            val fresh = paragraphs(note).filterNot { it in known }
            if (fresh.isNotEmpty()) sections += fresh.joinToString(PARAGRAPH_BREAK)
        }
        if (summary != null) {
            val firstSummary = db.summaryDao().summary(first.name)
            if (firstSummary == null) {
                db.summaryDao().upsert(CallSummaryEntry(first.name, summary.document, summary.model, summary.createdAt, summary.searchText))
                touched += first.name
            } else if (firstSummary.document != summary.document && summary.searchText.isNotBlank()) {
                // BabApps #582 §12: a first part whose summary IS the merged call's (an earlier run of this un-merge copied it) gets nothing
                // more; only a different summary of its own makes the merged one go into the note, once.
                val known = paragraphs(firstNote.orEmpty()).toSet()
                if (summary.searchText.trim() !in known) sections += summary.searchText.trim()
            }
        }
        if (sections.isNotEmpty()) {
            val appended = (listOf(heading).filter { it.isNotBlank() } + sections).joinToString("\n")
            val text = joinParagraphs(listOfNotNull(firstNote, appended))
            db.noteDao().upsertNote(RecordingNoteEntry(first.name, text, System.currentTimeMillis()))
            touched += first.name
        }

        splitTranscript(db, merged, parts)?.let { touched += it }
        carryMarksOut(db, merged, parts)?.let { touched += it }

        // Only now does the merged call let go of what it carried: every part holds it.
        if (starred) db.favouriteDao().deleteFor(merged.name)
        tags.forEach { db.tagDao().remove(merged.name, it) }
        if (note != null) db.noteDao().deleteNote(merged.name)
        // The merged call's own row changed too (it lost the star, tags or note): its ledger moves with it, in this transaction.
        if (starred || tags.isNotEmpty() || note != null) touched += merged.name
        return touched.toList()
    }

    private suspend fun splitTranscript(db: TranscriptDatabase, merged: CarrySide, parts: List<CarrySide>): List<String>? {
        val segments = db.transcriptDao().segmentsFor(merged.name)
        if (segments.isEmpty()) return null
        val template = db.transcriptDao().findTranscript(merged.name)
        val done = mutableListOf<String>()
        parts.forEach { part ->
            val duration = part.durationMs ?: return@forEach
            if (db.transcriptDao().segmentsFor(part.name).isNotEmpty()) return@forEach
            val mine = segments.filter { it.startMs >= part.offsetMs && it.startMs < part.offsetMs + duration }
            if (mine.isEmpty()) return@forEach
            val shifted = mine.map { it.copy(id = 0, displayName = part.name, startMs = it.startMs - part.offsetMs, endMs = it.endMs - part.offsetMs) }
            ensureTranscriptRow(db, part.name, template)
            db.transcriptDao().replaceSegments(part.name, shifted)
            done += part.name
        }
        return done.takeIf { it.isNotEmpty() }
    }

    private suspend fun carryMarksOut(db: TranscriptDatabase, merged: CarrySide, parts: List<CarrySide>): List<String>? {
        val marks = db.flagDao().flagsFor(merged.name)
        if (marks.isEmpty()) return null
        // A mark exactly on a later part's start is the seam the merge itself drew, not the user's.
        val seams = parts.drop(1).map { it.offsetMs }.toSet()
        val done = mutableListOf<String>()
        parts.forEach { part ->
            val duration = part.durationMs ?: return@forEach
            val mine = marks.filter { it !in seams && it >= part.offsetMs && it < part.offsetMs + duration }
                .map { it - part.offsetMs }
            val have = db.flagDao().flagsFor(part.name).toSet()
            val fresh = mine.filterNot { it in have }
            if (fresh.isEmpty()) return@forEach
            db.flagDao().upsertAll(fresh.map { RecordingFlagEntry(part.name, it) })
            done += part.name
        }
        return done.takeIf { it.isNotEmpty() }
    }

    // ---- shared -----------------------------------------------------------------------------------------

    private suspend fun ensureTranscriptRow(db: TranscriptDatabase, name: String, template: TranscriptEntry?) {
        if (db.transcriptDao().findTranscript(name) != null) return
        db.transcriptDao().upsertTranscript(
            TranscriptEntry(
                displayName = name,
                state = template?.state ?: com.baba.callvault.data.transcripts.db.TranscriptState.DONE,
                modelId = template?.modelId,
                language = template?.language,
                updatedAt = System.currentTimeMillis(),
            )
        )
    }

    internal fun paragraphs(text: String): List<String> =
        text.split(PARAGRAPH_BREAK).map { it.trim() }.filter { it.isNotEmpty() }

    /** [texts] as paragraphs, each distinct paragraph once, in order. */
    internal fun joinParagraphs(texts: List<String>): String =
        texts.flatMap { paragraphs(it) }.distinct().joinToString(PARAGRAPH_BREAK)
}
