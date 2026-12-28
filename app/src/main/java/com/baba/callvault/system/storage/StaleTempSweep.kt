/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import java.io.File

/** Count unlabelled call recordings. Merge scratch is user-recoverable regardless of age. */
@Suppress("UNUSED_PARAMETER")
object StaleTempSweep {

    /** Historical sweep threshold, retained for callers testing old leftovers. */
    const val MAX_AGE_MS = 24L * 60 * 60_000L

    data class Result(
        val mergeStageDeleted: Int = 0,
        val mergeTempDeleted: Int = 0,
        val bytesFreed: Long = 0L,
        /** `rec_stage_*` files with no note beside them: kept, reported so a report can say how much sits there. */
        val noteLessStagedCount: Int = 0,
        val noteLessStagedBytes: Long = 0L,
    ) {
        val anythingToSay: Boolean get() = mergeStageDeleted > 0 || mergeTempDeleted > 0 || noteLessStagedCount > 0
    }

    fun run(
        stagingDir: File?,
        mergeTempDir: File?,
        nowMs: Long,
        isLive: (File) -> Boolean = LiveStagingFiles::isLive,
    ): Result {
        var noteLess = 0
        var noteLessBytes = 0L
        stagingDir?.listFiles().orEmpty().forEach { file ->
            if (SafHelper.isStagedRecording(file) && !StagingNote.fileFor(file).exists() && file.length() > 0L) {
                noteLess++
                noteLessBytes += file.length()
            }
        }
        return Result(noteLessStagedCount = noteLess, noteLessStagedBytes = noteLessBytes)
    }

    /** Neither old downloads nor old joins warrant scheduling a cleanup job. */
    fun hasStale(stagingDir: File?, mergeTempDir: File?, nowMs: Long): Boolean = false
}
