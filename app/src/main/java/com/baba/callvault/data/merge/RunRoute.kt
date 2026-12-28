/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import android.net.Uri
import androidx.work.WorkManager
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.system.storage.CloudCopyPolicy
import com.baba.callvault.system.storage.StorageRouter
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.PromotedWork
import com.baba.callvault.utils.runCatchingSuspend

/** Route a live result only after releasing the reservations. */
internal object RunRoute {

    private const val TAG = "CV:RunRoute"

    /** Test seam for the world: cancels the unique copy work of one name. */
    internal var cancelCopy: (Context, String) -> Unit = { context, name ->
        PromotedWork.cancelUniqueWork(WorkManager.getInstance(context), StorageRouter.copyWorkName(name))
    }

    /**
     * First cancels every released name's copy work (F8: a busy requeue with hours of delay would swallow the route under KEEP). Then
     * routes [first] (the merge output, the restored parts), then every other released name that is not [retired] and has a phone copy,
     * no Drive copy, and may go to the cloud. A retired name is cancelled and never routed: its files are gone.
     */
    suspend fun afterRelease(context: Context, released: Collection<String>, retired: Set<String>, first: List<String>) {
        if (com.baba.callvault.data.AppPreferences(context).getStorageTarget() != com.baba.callvault.data.StorageTarget.BOTH) return
        // A name with a lease out has a copy RUNNING (a run refused after its drain timed out): that copy is never stopped mid-upload.
        for (name in released) {
            if (com.baba.callvault.data.AppPreferences(context).getStorageTarget() != com.baba.callvault.data.StorageTarget.BOTH) return
            if (com.baba.callvault.system.storage.UploadLeases.outOn(listOf(name)).isNotEmpty()) continue
            runCatchingSuspend { cancelCopy(context, name) }.onFailure { AppLogger.w(TAG, "Copy work not cancelled: ${it.javaClass.simpleName}") }
        }
        val dao = RecordingDatabase.get(context).recordingDao()
        val routed = HashSet<String>()
        for (name in first + released) {
            if (name in retired || !routed.add(name)) continue
            val row = dao.findByName(name) ?: continue
            val local = row.localUri ?: continue
            if (name !in first && (row.driveUri != null || !CloudCopyPolicy.mayGoToCloud(name))) continue
            runCatchingSuspend { StorageRouter.routeCopy(context, Uri.parse(local), name, MergeService.mimeFor(name.substringAfterLast('.', "m4a")), fromCatchUp=false, bothOnly=true) }
                .onFailure { AppLogger.w(TAG, "A released call was not routed: ${it.javaClass.simpleName}") }
        }
    }
}
