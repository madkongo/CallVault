/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

/**
 * Why a merge or un-merge did not happen. The screen shows words chosen for this value in the person's language
 * (see ui/common/MergeFailureText.kt); [log] is the English sentence for the log and the support report only, so an
 * exception message, a file name or a call name never reaches a toast (BabApps #444, N2-097).
 */
enum class MergeFailure(val log: String) {
    NEEDS_TWO("A merge needs at least two calls"),
    DUPLICATE_PART("The same call was chosen twice"),
    NOT_AVAILABLE("A call is not in the catalog, or is not on the phone or in Drive"),
    DRIVE_DOWNLOAD_FAILED("A call could not be downloaded from Drive"),
    FOLDER_MISSING("No recordings folder is set"),
    SAVE_FAILED("The merged recording could not be saved to the folder"),
    FORMAT_MISMATCH("The calls were saved in different formats"),
    CHANNELS_MISMATCH("One call kept each side on its own channel and the other did not"),
    SAMPLE_RATE_MISMATCH("The calls were recorded at different sample rates"),
    JOIN_FAILED("The recordings could not be joined"),
    READ_BACK_FAILED("The merged recording could not be read back"),
    INCOMPLETE("The merged recording was incomplete"),
    NOT_A_MERGE("This recording was not made by merging"),
    MERGED_NOT_ON_PHONE("The merged recording must be on the phone to take apart"),
    UNMERGE_FAILED("The recording could not be taken apart, so nothing was changed"),
    UNMERGE_PART_INCOMPLETE("A recovered call was incomplete, so nothing was changed"),
    RESTORE_FAILED("A call could not be restored to the folder; nothing was changed"),
    RESTORE_FAILED_PARTIAL("A call could not be restored to the folder; a partly restored call may be left"),
    CATALOGUE_FAILED("A call could not be restored to the library; nothing was changed"),
    CATALOGUE_FAILED_PARTIAL("A call could not be restored to the library; a partly restored call may be left"),
    /** G11-A: earlier note and tag saves did not finish within the bound, so nothing was started. */
    BUSY("Earlier note or tag saves are still being written; nothing was started"),
    /** BabApps #582: a merge or un-merge of this call is already running; it finishes on its own. */
    UNMERGE_RUNNING("A merge or un-merge of this call is already running; nothing was started"),
    /** BabApps #582: the calls are restored but removing the joined call did not finish; the next app start finishes it. */
    UNMERGE_UNFINISHED("The calls are restored but removing the joined call did not finish; the next app start finishes it"),
    /** BabApps #582: a call is in progress; the app-start resume of an un-merge waits for it to end (never shown for a person's own un-merge). */
    CALL_ACTIVE("A call is in progress; the un-merge continues when it ends"),

    /** G09-A F2: the distribution is frozen while a skip list is unreadable or unreviewed, and a merge or un-merge would copy and delete calls. */
    FROZEN("Backups and clean-up are paused until the skip list is reviewed; nothing was started"),

    /** BabApps #582 D3: the one delete lock was not free within 30 s; nothing was started (retry later). */
    BUSY_DELETING("Another delete is still running; nothing was started"),

    /** BabApps #582 D3: a call has a pending delete the person asked for; the app-start drain finishes it (final for this tap). */
    BEING_DELETED("A delete of this call has not finished; nothing was started"),

    /** BabApps #582 D5: a copy of the call to Drive did not finish within the 120 s drain; nothing was changed (retry later). */
    DRIVE_COPY_RUNNING("A copy of this call to Drive is still running; nothing was changed"),

    /** BabApps #582 D3: no free name for the merged recording, or a name that cannot be journaled; nothing was changed. */
    NAME_UNAVAILABLE("No free name for the merged recording; nothing was changed"),

    /** BabApps #582 D1: the run's journal could not be written; nothing was changed. */
    STORAGE("The run's record could not be written; nothing was changed"),
}
