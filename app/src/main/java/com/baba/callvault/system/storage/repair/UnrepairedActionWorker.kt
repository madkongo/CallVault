/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.baba.callvault.utils.AppLogger
import java.io.File

/**
 * Runs one Home-card action (G02-E §5e) off the main thread and outside the screen's lifetime: once tapped, "Save raw file anyway",
 * "Try again" or "Sounds right" finishes even if Home is left. The raw is named by its path in waiting storage; the action re-reads
 * its note under the repair lock and does nothing to a raw whose state no longer allows it.
 */
class UnrepairedActionWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val path = inputData.getString(KEY_RAW) ?: return Result.success()
        val raw = File(path)
        // Only a file in waiting storage: never a path from anywhere else.
        if (raw.parentFile?.canonicalPath != java.io.File(applicationContext.filesDir, com.baba.callvault.system.storage.WaitingRecordings.DIR_NAME).canonicalPath) return Result.success()
        when (inputData.getString(KEY_ACTION)) {
            ACTION_RETRY -> UnrepairedRecordings.retry(applicationContext, raw)
            ACTION_SOUNDS_RIGHT -> UnrepairedRecordings.soundsRight(applicationContext, raw)
            ACTION_SAVE_RAW -> UnrepairedRecordings.saveRaw(applicationContext, raw)
        }
        return Result.success()
    }

    companion object {
        const val KEY_RAW = "raw"
        const val KEY_ACTION = "action"
        const val ACTION_RETRY = "retry"
        const val ACTION_SOUNDS_RIGHT = "sounds_right"
        const val ACTION_SAVE_RAW = "save_raw"

        fun run(context: Context, raw: File, action: String) {
            runCatching {
                WorkManager.getInstance(context).enqueue(
                    OneTimeWorkRequestBuilder<UnrepairedActionWorker>().setInputData(workDataOf(KEY_RAW to raw.absolutePath, KEY_ACTION to action)).build(),
                )
            }.onFailure { AppLogger.e("CV:Unrepaired", "Could not queue the card action: ${it.message}", it) }
        }
    }
}
