/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import com.baba.callvault.data.transcripts.db.TranscriptEntry
import com.baba.callvault.data.transcripts.db.TranscriptState

/**
 * What the Transcripts page shows, decided away from the screen that draws it.
 *
 * Pure because every wrong answer here still renders perfectly. A transcript listed under the wrong
 * heading, a row for a recording that was deleted months ago, or a count that disagrees with the hub
 * card the user just tapped are all silent: nothing crashes, nothing is logged, and the only way to
 * find out is to notice. So the grouping is a function over two lists and is tested as one.
 */
object TranscriptsPage {

    /**
     * The page's three groups, in the order they are drawn.
     *
     * @param working  Queued or running — what the queue is about to produce, or is producing.
     * @param failed   The last attempt did not finish. Kept visible rather than dropped: the
     *                 scheduler deliberately never retries a FAILED row, so a transcription that
     *                 died is invisible for ever unless something says so.
     * @param ready    Readable: every DONE row without exception, plus an open "Transcribe again"
     *                 (QUEUED or RUNNING, its old words kept, G10 §7.2), which is also in [working].
     *                 **Its DONE rows are what the hub counts** ([readyCount]), so the card's number
     *                 and the page's header are the same set rather than two that happen to agree.
     */
    data class Groups(
        val working: List<TranscriptEntry>,
        val failed: List<TranscriptEntry>,
        val ready: List<TranscriptEntry>,
        /**
         * Files imported to be transcribed that nothing is currently accounting for — by display
         * name, because there is no transcript row to carry.
         *
         * **This group is a safety net, not a feature.** A transcribe-only import is deliberately
         * kept out of the recordings list, so while it has a transcript row it is visible here and
         * nowhere else. The row can go away underneath it: a Stop deletes it, so does a refusal for
         * length, and a process death between the copy and the enqueue means one was never written.
         * Without this group the file would then exist on disk and in no list anywhere — audio the
         * user can neither find, nor play, nor retry, nor delete. Which is one step from having lost
         * it, and losing it is the outcome the whole feature is arranged to prevent.
         */
        val waiting: List<String> = emptyList(),
    ) {
        /**
         * The Ready header's number: DONE rows only, exactly [com.baba.callvault.data.transcripts.LibraryCounts.transcribed], the
         * hub card's count. A redo row in [ready] is also in [working] and is not counted twice (G10-F r2, K-M1).
         */
        val readyCount: Int get() = ready.count { it.state == TranscriptState.DONE }

        /** Nothing at all to show — the page's empty state, not merely "nothing readable". */
        val isEmpty: Boolean
            get() = working.isEmpty() && failed.isEmpty() && ready.isEmpty() && waiting.isEmpty()

        /**
         * The rows a "select all" may pick: the DONE ([ready]) transcripts only. It matches the rows
         * that render a selection toggle — a working, failed or waiting row has no selectable line — so
         * select-all can never pick something the user could not pick by hand.
         */
        fun selectableNames(): Set<String> =
            ready.filter { it.state == TranscriptState.DONE }.mapTo(mutableSetOf()) { it.displayName }

        /**
         * The groups as the search line shows them: only the readable transcripts named in [names],
         * in their order. The other groups have no words to search yet, so a search shows none of
         * them — a row with nothing in it that could have matched is not a result.
         */
        fun matching(names: Set<String>): Groups = Groups(
            working = emptyList(),
            failed = emptyList(),
            ready = ready.filter { it.displayName in names },
        )

        /**
         * Every group cut down to [names], keeping each group (#690 D10): a collection's tab shows its failed, queued, working and
         * waiting members too, which [matching] (ready only, for a search) would drop.
         */
        fun narrowedTo(names: Set<String>): Groups = Groups(
            working = working.filter { it.displayName in names },
            failed = failed.filter { it.displayName in names },
            ready = ready.filter { it.displayName in names },
            waiting = waiting.filter { it in names },
        )

        /** Every distinct call the page shows: a collection's tab count (#690 D10). */
        fun shownNames(): Set<String> =
            (working.map { it.displayName } + failed.map { it.displayName } + ready.map { it.displayName } + waiting).toSet()
    }

    /**
     * Groups [entries] for the page.
     *
     * **Every entry is kept, including one whose recording is gone.** That was not the first answer:
     * dropping them looked tidier, and on the emulator it immediately produced the defect this page
     * exists to avoid — the hub card said "4 transcribed", the page listed three, and nothing
     * anywhere explained the missing one. The card counts DONE rows in the transcripts database and
     * cannot see the recordings catalog, so anything this filters out is a number the user can catch
     * the app lying about by counting.
     *
     * An orphan is rare rather than impossible: the two are separate databases with no foreign key
     * between them, so the delete cascade has to be called by hand and a recording can be gone while
     * its transcript is still being cleaned up. Keeping it is also the honest reading of what it is —
     * the text really is still there and still readable. Only the audio has gone, and the page draws
     * such a row with what it does know rather than pretending to a date and a contact it does not.
     *
     * Input order is preserved inside each group, so the caller's ORDER BY is the page's order and
     * this function has no opinion about what "newest" means.
     *
     * @param transcribeOnly every transcribe-only import still on the device, by display name. The
     *   ones with a transcript row are already in the three groups above and are filtered out here;
     *   what is left is [Groups.waiting], which exists so that such a file is never in no list at
     *   all. Empty for a library that has never had one, which is every library until someone shares
     *   a voice note.
     * @param redoNames the names with a "Transcribe again" open ([TranscribeAgainBackup], G10 §7.2): a QUEUED or RUNNING row
     *   among them is in working AND in ready, because its old words are still there and readable. Null = the backup could
     *   not be read: working only (unknown never shows a row as readable). Select-all never picks one (its words are being
     *   replaced), see [Groups.selectableNames].
     */
    fun group(
        entries: List<TranscriptEntry>,
        transcribeOnly: List<String> = emptyList(),
        redoNames: Set<String>? = emptySet(),
    ): Groups {
        val accounted = entries.mapTo(HashSet()) { it.displayName }
        val redo = redoNames.orEmpty()
        return Groups(
            working = entries.filter { isWorking(it) },
            failed = entries.filter { it.state == TranscriptState.FAILED },
            ready = entries.filter { it.state == TranscriptState.DONE || (isWorking(it) && it.displayName in redo) },
            waiting = transcribeOnly.filterNot { it in accounted },
        )
    }

    /** Queued or running: what the queue is about to produce, or is producing. */
    fun isWorking(entry: TranscriptEntry): Boolean =
        entry.state == TranscriptState.QUEUED || entry.state == TranscriptState.RUNNING
}
