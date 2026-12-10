/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/**
 * PART A owns this file. The timed empty (unique periodic, KEEP; F19), its daily retry of UNKNOWN entries (F8), and the drain at
 * app start. Held by the distribution freeze (FrozenConsumer.TRASH_EMPTY, F16).
 */
class TrashEmptyWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result =
        throw NotImplementedError("#539 part A: TrashEmptyWorker.doWork")

    companion object {
        const val WORK_NAME = "cv_trash_empty"
        const val ONCE_NAME = "cv_trash_empty_now"

        /** A seam for the tests; production always uses [RecordingTrash.get]. */
        internal var trashFor: (Context) -> RecordingTrash = { RecordingTrash.get(it) }

        /** Unique periodic work, ExistingPeriodicWorkPolicy.KEEP. Called from CallVaultApplication (part A's edit there). */
        fun schedule(context: Context): Unit =
            throw NotImplementedError("#539 part A: TrashEmptyWorker.schedule")

        /** One run now (app start, after a keep-time change). */
        fun runOnce(context: Context): Unit =
            throw NotImplementedError("#539 part A: TrashEmptyWorker.runOnce")
    }
}
