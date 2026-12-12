/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.merge

import android.content.Context
import com.baba.callvault.utils.PlaybackLog
import com.baba.callvault.utils.PlaybackOp
import kotlinx.coroutines.CancellationException

/**
 * The seam between a merge and the player (GitHub #96, BabApps #536, review R2-M3). [MergeService] calls
 * [beforeConsuming] right before it deletes the recordings a merge replaces, so a playing recording never loses its file
 * under the player. The data layer imports nothing of the services: the playback session registers itself as [listener].
 *
 * Awaited by the caller, so the stop lands before the delete. A failing listener is logged (always on) and never fails a
 * merge that has already been verified.
 */
object PlaybackStopHook {

    fun interface Listener {
        suspend fun beforeConsuming(context: Context, names: Collection<String>)
    }

    @Volatile
    var listener: Listener? = null

    suspend fun beforeConsuming(context: Context, names: Collection<String>) {
        val l = listener ?: return
        try {
            l.beforeConsuming(context, names)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PlaybackLog.callFailed(context, PlaybackOp.MERGE_HOOK, e)
        }
    }
}
