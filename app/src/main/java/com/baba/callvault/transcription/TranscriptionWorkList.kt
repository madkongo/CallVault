/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.TimeUnit

/**
 * The bounded WorkManager reads G10-B decides on (§0 source states, §12 Q8).
 *
 * Null means UNREAD: it threw or did not answer within [QUERY_SECONDS]. A caller never reads null as "no work" (§0b Q5).
 * Blocking: call off the main thread only.
 */
internal object TranscriptionWorkList {

    private const val TAG = "CV:TranscriptionWorkList"

    /** One WorkManager query's bound (§12 Q8). */
    const val QUERY_SECONDS = 5L

    /** Test seam: answers every read as UNREAD, the way a WorkManager that does not answer would. */
    @VisibleForTesting
    @Volatile
    var unreadForTest: Boolean = false

    fun byTag(context: Context, tag: String): List<WorkInfo>? = read("tag") {
        WorkManager.getInstance(context).getWorkInfosByTag(tag).get(QUERY_SECONDS, TimeUnit.SECONDS)
    }

    fun byUniqueName(context: Context, name: String): List<WorkInfo>? = read("unique") {
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(name).get(QUERY_SECONDS, TimeUnit.SECONDS)
    }

    private inline fun read(what: String, query: () -> List<WorkInfo>): List<WorkInfo>? {
        // The debug hook `tx_wm_unread` (G10 §0, debug builds only) drives every UNREAD row on a device.
        if (unreadForTest || com.baba.callvault.server.DebugFaults.current().has(com.baba.callvault.server.DebugFaults.Fault.TX_WM_UNREAD)) return null
        return runCatching(query).onFailure {
            AppLogger.w(TAG, "WorkManager $what read failed: ${it.javaClass.simpleName}")
        }.getOrNull()
    }
}
