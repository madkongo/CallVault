/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class UnMergeLines(override val text: String) : LogTemplate {
    BUSY("un-merge: refused, a run for this call is already in progress"),
    SWEPT("un-merge: removed {} working folder(s) left by earlier runs"),
    RESUMED("un-merge: {} part(s) already restored by an earlier run were reused, not published again"),
    SPLIT_FAILED("un-merge: cutting the parts failed ({}); the merged call is untouched"),
    PART_INCOMPLETE("un-merge: a cut part was incomplete; nothing was changed"),
    STOPPED_EARLY("un-merge: cancelled while the parts were being cut; nothing was changed"),
    PUBLISH_FAILED("un-merge: restoring part {} of {} failed; undone: {}; the merged call is kept"),
    CATALOGUE_FAILED("un-merge: cataloguing part {} of {} failed; undone: {}; the merged call is kept"),
    CARRY_FAILED("un-merge: the merged call's data was not moved onto its parts; the merged call is kept"),
    THREW("un-merge: step {} threw ({})"),
    DONE("un-merge: {} part(s) restored, the merged call removed"),
    UNSEEN_RESULT("un-merge: the screen was closed before the result arrived; finished ok={}"),
    REFUSED("un-merge: refused, {}"),
    NOTE_FAILED("un-merge: a published part could not be noted for a re-run; a re-run may publish it again"),
    JOURNAL_NOT_CLEARED("un-merge: the record of published parts could not be removed; a re-run checks each document before reusing it"),
    FOLDER_NOT_REMOVED("un-merge: the working folder could not be removed; the next run removes it"),
    ADOPT_REJECTED("un-merge: a part an earlier run published did not match its cut and is published again"),
    UNDO_THREW("un-merge: taking back a restored part threw ({})"),
    RESUMING("un-merge: finishing an un-merge an earlier run did not finish (attempt {} of {})"),
    ATTEMPT_FAILED("un-merge: attempt {} did not finish ({})"),
    ATTEMPT_NOT_COUNTED("un-merge: the attempt could not be counted in the journal, so it was not made"),
    WAITING("un-merge: waiting, not attempted now ({}); nothing was changed"),
    GIVING_UP("un-merge: giving up for now ({}); the restored calls and the merged call are kept"),
    ROWS_NOT_UNDONE("un-merge: {} catalogue row(s) could not be put back after a failed un-merge"),
    MERGED_COPY_KEPT("un-merge: the merged call's {} copy was not removed (the folder refused)"),
    ROW_KEPT("un-merge: the merged call's row was not removed; the merged call is kept and running it again finishes it"),
    RETIRED_PARTLY("un-merge: {} part(s) restored; the merged call was removed only partly"),
    BUSY_SKIPPED("{} skipped: a merge or un-merge of this call is running"),
    JOURNAL_DROPPED("un-merge: dropped the record of an un-merge whose merged call is gone"),
    JOURNAL_GONE("un-merge: no record of an unfinished un-merge is left (finished or dropped meanwhile); nothing to resume"),
    REFUND_FAILED("un-merge: a postponed attempt could not be given back; it stays counted"),
    WAIT_COUNTED("un-merge: a call was up through the whole wait; app start {} of {} in a row"),
    NOTICE_NOT_POSTED("un-merge: the notice was not posted ({}); the Home card shows it and the next start tries again"),
    PARK_NOT_MARKED("un-merge: the parked mark could not be written; the Home card may be missing until the next start"),
    RETRY_FROM_HOME("un-merge: finishing a parked un-merge, asked for from Home"),
    NOTICE_CLEARED("un-merge: the stuck notice was withdrawn, {}"),
    MERGE_INPUT_KEPT("merge: an original's {} copy was not removed (the folder refused); it stays in the library"),
    MERGED_FILE_ALREADY_GONE("un-merge: the merged call's phone file was already gone; only its entry is removed"),
    ;
    override val area get() = "UNMERGE"
}
