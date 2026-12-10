/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import com.baba.callvault.system.storage.DriveCopyJournal
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.TrashRouteLines

/**
 * #539 part B: the "Moved to trash · Undo" snackbar's Undo. It restores exactly the entries the trash just created (their keys carry
 * trashedAt, never "the newest entry of the name": an older trash of the same name stays where it is), through
 * [RecordingTrash.restore] (part A), and says always-on how many came back. One that did not (its name was taken, Drive did not answer,
 * the restore threw) stays in the trash, where the Trash screen shows why: nothing is lost by a failed Undo.
 */
object TrashUndo {

    private const val TAG = "CV:TrashUndo"

    /**
     * Restores [keys]; [unmatched] more were asked for but have no known key (their entries could not be read back after the trash),
     * so they stay in the trash and count as not restored. Returns how many came back. Never throws.
     */
    suspend fun restore(context: Context, keys: List<TrashKey>, unmatched: Int = 0): Int {
        val keys = keys.distinct()
        if (keys.isEmpty() && unmatched == 0) return 0
        val results = if (keys.isEmpty()) emptyMap() else runCatchingSuspend { TrashDeleteRouter.seams.trash(context).restore(keys).results }
            .onFailure { AppLogger.w(TAG, "The undo of a trash failed: ${it.javaClass.simpleName}") }
            .getOrDefault(emptyMap())
        val restored = keys.count { results[it] is RestoreResult.Restored }
        val line: SafeLine = SafeLine.of(TrashRouteLines.UNDO_RESULT, Arg.count(restored), Arg.count(keys.size - restored + unmatched))
        AppLogger.i(TAG, line.render())
        runCatchingSuspend { DriveCopyJournal.record(context, line) }
        return restored
    }
}
