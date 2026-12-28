/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog.templates

enum class UnMergeLines(override val text: String) : LogTemplate {
    THREW("un-merge: step {} threw ({})"),
    UNSEEN_RESULT("un-merge: the screen was closed before the result arrived; finished ok={}"),
    REFUSED("un-merge: refused, {}"),
    NOTICE_CLEARED("un-merge: the stuck notice was withdrawn, {}"),
    HELD_SKIPPED("{} skipped: a merge or un-merge holds this call ({} more since the last line)"),
    GUARD_UNREADABLE("merge: old operation records unreadable"),
    CREATE_FAILED("merge: creation failed at {}"),
    CREATED("merge: created {}, count {}"),
    SCRATCH_LEFT("merge: unfinished copy retained, {}"),
    HISTORY_CLOSED("merge: stopped old operation"),
    LEASE_DRAIN_WAIT("merge: waiting for {} copy(ies) to Drive to finish before starting"),
    LEASE_DRAIN_TIMEOUT("merge: {} copy(ies) to Drive did not finish within the wait; nothing was changed"),
    LEASE_OVERDUE("drive: an upload lease is past its deadline and not released; claims on its call are refused until it ends"),
    CLAIM_REFUSED("merge: a claim was refused ({})"),
    RUN_CLAIMED("merge: a {} run claimed its calls"),
    RUN_JOURNAL_NOT_CLEARED("merge: a run journal could not be removed; it remains inactive on the Home card"),
    LANDED_FOR_HIDDEN_PART("drive: a copy landed for a hidden merge part ({}); no row was made"),
    SEED_SKIPPED_MERGE("seed: {} name(s) held by a merge or hidden as merge parts were left out"),
    RESCAN_HIDDEN_PART_INCOMPLETE("rescan: a file under a hidden part's name cannot be identified safely and was left out"),
    ADOPTION_CHECK_FAILED("adoption: the merge manifest could not be read ({}); the file was left out"),
    RCW_DEVICE_KEPT_HELD("drive: the phone copy was kept, its call is held by a merge or un-merge; the next move decides"),
    ;
    override val area get() = "UNMERGE"
}
