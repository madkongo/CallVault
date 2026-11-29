/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.userdata.UserSidecarBackfill
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.system.storage.RetentionSweepWorker
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.templates.MiscLines

/**
 * DEBUG BUILDS ONLY. Hooks for the BabApps #431 device runs (tools/device-checks/g01-*.sh); a release build has neither the class nor the
 * manifest entry. Each action writes one line, "user data debug: ...", to the always-on log.
 *
 *  - `RUN_RETENTION_NOW`   : runs the retention sweep once, now (the real worker, the real rules).
 *  - `CLEAR_FINGERPRINTS`  : forgets every catalog fingerprint, so a rename outside the app is the "no fingerprint" case.
 *  - `RUN_USER_BACKFILL`   : writes every dirty user block now.
 *
 * Send with: `adb shell am broadcast -a com.baba.callvault.debug.<ACTION> -n <pkg>/com.baba.callvault.debug.UserDataDebugReceiver`.
 */
class UserDataDebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val result = goAsync()
        Thread {
            try {
                val line = when (intent.action) {
                    ACTION_RETENTION -> {
                        WorkManager.getInstance(app).enqueue(OneTimeWorkRequestBuilder<RetentionSweepWorker>().build())
                        SafeLine.of(MiscLines.DBG_UD_RETENTION)
                    }
                    ACTION_CLEAR_FINGERPRINTS -> {
                        val dao = RecordingDatabase.get(app).recordingDao()
                        val rows = kotlinx.coroutines.runBlocking { dao.getAll() }
                        kotlinx.coroutines.runBlocking { rows.filter { it.fingerprint != null }.forEach { dao.upsert(it.copy(fingerprint = null)) } }
                        SafeLine.of(MiscLines.DBG_UD_CLEARED, Arg.count(rows.count { it.fingerprint != null }))
                    }
                    ACTION_BACKFILL -> {
                        val report = kotlinx.coroutines.runBlocking { UserSidecarBackfill.runBatches(app) }
                        SafeLine.of(MiscLines.DBG_UD_BACKFILL, Arg.count(report.written), Arg.count(report.failed))
                    }
                    else -> SafeLine.of(MiscLines.DBG_UNKNOWN_ACTION)
                }
                TransportTimeline.event(app, SafeLine.of(MiscLines.DBG_UD, Arg.line(line)))
            } finally {
                result.finish()
            }
        }.apply { isDaemon = true; name = "cv-user-data-debug" }.start()
    }

    companion object {
        const val ACTION_RETENTION = "com.baba.callvault.debug.RUN_RETENTION_NOW"
        const val ACTION_CLEAR_FINGERPRINTS = "com.baba.callvault.debug.CLEAR_FINGERPRINTS"
        const val ACTION_BACKFILL = "com.baba.callvault.debug.RUN_USER_BACKFILL"
    }
}
