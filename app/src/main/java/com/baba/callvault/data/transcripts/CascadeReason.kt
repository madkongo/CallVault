/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

/**
 * Why a recording's user data (transcript, note, summary, tags, star, marks) is being deleted (BabApps #431).
 *
 * Required by every cascading call, with no default, so nothing can cascade by accident; `CascadeReasonGuardTest` fails
 * the build when a call site does not name one.
 */
enum class CascadeReason {
    /** The user deleted the recording (or its last copy). */
    USER_DELETE,

    /** The clean-up (age or size cap) took the last copy. A starred recording is never taken by it. */
    RETENTION_DELETE,

    /** A merge or an un-merge retired a recording whose data was first moved by `UserDataCarrier.carry`. */
    MERGE_RETIRE_AFTER_CARRY,

    /** BabApps #582 D9: an interrupted merge was undone; only the output's own copied data, never visible (D17), goes. */
    MERGE_ROLLBACK,
}
