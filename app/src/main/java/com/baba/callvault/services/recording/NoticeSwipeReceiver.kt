/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.baba.callvault.ProcessScope
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import kotlinx.coroutines.launch

/**
 * The user swiped a folded not-recorded notice away (W3-G12 §4.1, review M4): the next failure on that route alerts again, however
 * recent the last alert was. Not exported; only the notice's own delete intent reaches it. It can start a cold process, so the saved run
 * is loaded under the lock before the mark is set, and the mark is on disk (the `cv-state` queue is flushed) before the receiver ends.
 */
class NoticeSwipeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val route = runCatching { NoticeRoute.valueOf(intent.getStringExtra(EXTRA_ROUTE).orEmpty()) }.getOrNull() ?: return
        if (route == NoticeRoute.NONE) return
        val pending = goAsync()
        val app = context.applicationContext
        ProcessScope.scope.launch {
            try {
                ErrorNoticeRuns.markSwiped(app, route)
                AlwaysOnWriter.flush(FLUSH_MS)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val EXTRA_ROUTE = "route"
        private const val FLUSH_MS = 2_000L
    }
}
