/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.RecordingEntry

/**
 * The small, pure questions the retention sweep asks before it does its own checks (the other folder's marks, the same-run Drive check,
 * the trash lock), kept apart so each has one definition (BabApps #157). The sweep decides every deletion from these and its own checks.
 */
object RetentionPlan {

    /** The age pass wants [entry]'s phone copy: it has one, sizes are trusted, and it is older than the phone period. */
    fun localAgeDue(entry: RecordingEntry, sizesTrusted: Boolean, localCutoff: Long?): Boolean =
        entry.localUri != null && sizesTrusted && RetentionPolicy.isExpired(entry.lastModified, localCutoff)

    /** The age pass wants [entry]'s Drive copy: it has one and it is older than the Drive period. */
    fun driveAgeDue(entry: RecordingEntry, driveCutoff: Long?): Boolean =
        entry.driveUri != null && RetentionPolicy.isExpired(entry.lastModified, driveCutoff)

    /** The cap's candidates. [isProtected] says whether a keep mark protects the entry's phone copy. */
    fun capCandidates(
        rows: List<RecordingEntry>, mergedNames: Set<String>, target: StorageTarget, isProtected: (RecordingEntry) -> Boolean,
    ): List<StorageCapPolicy.Candidate> = rows.mapNotNull { StorageCapPolicy.candidateFor(it, isProtected(it), target, mergedNames) }
}
