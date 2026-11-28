/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.system.storage.repair

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.baba.callvault.utils.AppLogger

/**
 * Runs one tap on a 2.5.1 original (G02-E2; design §5c, §5e) off the main thread and outside the screen's lifetime: "Repair it" in the
 * player, and "Try again", "OK", "Sounds right" and "Delete the unplayable original" on the Home card. Each action re-reads the
 * original's state under its lock and does nothing when that state no longer allows it. The request names the original by its
 * catalog name (and, for "Repair it", the copy the user tapped); the worker never takes a path.
 */
class OriginalActionWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val name = inputData.getString(KEY_NAME) ?: return Result.success()
        val context = applicationContext
        when (inputData.getString(KEY_ACTION)) {
            ACTION_REPAIR -> inputData.getString(KEY_URI)?.let { RepairOriginals.enqueueFromPlayer(context, name, it) }
            ACTION_RETRY -> RepairOriginals.tryAgain(context, name)
            ACTION_OK -> RepairOriginals.keptBothSeen(context, name)
            ACTION_SOUNDS_RIGHT -> RepairOriginals.soundsRight(context, name)
            ACTION_DELETE_ORIGINAL -> RepairOriginals.deleteOriginal(context, name)
        }
        return Result.success()
    }

    companion object {
        const val KEY_NAME = "name"
        const val KEY_URI = "uri"
        const val KEY_ACTION = "action"
        const val ACTION_REPAIR = "repair"
        const val ACTION_RETRY = "retry"
        const val ACTION_OK = "ok"
        const val ACTION_SOUNDS_RIGHT = "sounds_right"
        const val ACTION_DELETE_ORIGINAL = "delete_original"

        fun run(context: Context, name: String, action: String, uri: String? = null) {
            runCatching {
                WorkManager.getInstance(context).enqueue(
                    OneTimeWorkRequestBuilder<OriginalActionWorker>().setInputData(workDataOf(KEY_NAME to name, KEY_ACTION to action, KEY_URI to uri)).build(),
                )
            }.onFailure { AppLogger.e("CV:RepairOriginals", "Could not queue the action: ${it.message}", it) }
        }
    }
}
