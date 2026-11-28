/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import com.baba.callvault.data.transcripts.db.TranscriptDatabase
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.net.HttpOneRun
import com.baba.callvault.transcription.cloud.CloudError
import com.baba.callvault.transcription.cloud.TranscriptionService
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallEndLines

/**
 * The user gave the http OK for the custom server (W3-G13 §16.5; general r1 M1, M3): every recording whose last run ended
 * FAILED with [CloudError.HTTP_OK_NEEDED] goes back in the queue, to the custom server, as a run the user asked for.
 *
 * Once per failure: each row is flipped from FAILED (with that code) to QUEUED by one conditional update, and only a row this
 * call flipped is enqueued, so a second OK, or two at once, queue nothing twice. The flip comes first: a process death between
 * the flip and the enqueue leaves a QUEUED row, which the queue drain picks up ([TranscriptionQueue.pending]), never a row that
 * waits for an OK it already has. A "transcribe again" whose earlier transcript was put back is not FAILED, so it is not here.
 */
object HttpOkRequeue {

    /** How many recordings were queued again. Off the main thread (Room, WorkManager). */
    suspend fun afterOk(context: Context, now: () -> Long = System::currentTimeMillis): Int {
        val app = context.applicationContext
        val dao = TranscriptDatabase.get(app).transcriptDao()
        val waiting = dao.displayNamesFailedWith(CloudError.HTTP_OK_NEEDED)
        val requeued = waiting.filter { name -> dao.requeueIfFailedWith(name, CloudError.HTTP_OK_NEEDED, now()) == 1 }
        requeued.forEach { name ->
            TranscriptionScheduler.requestNow(app, name, userRequested = true, service = TranscriptionService.CUSTOM)
        }
        TranscriptNotifier.clearHttpOkNeeded(app)
        if (requeued.isNotEmpty()) CallEndLog.record(app, SafeLine.of(CallEndLines.HTTP_OK_REQUEUED, Arg.count(requeued.size)))
        return requeued.size
    }

    /**
     * The OK on a network whose key cannot be read (general r2 M1): nothing is kept, so exactly ONE waiting recording is sent
     * NOW, by a normal user-requested run in this process, under the in-memory one-run token ([HttpOneRun]; 60 s, bound to
     * [origin] and [isPrivate]). The token is granted before the run is requested. The others stay waiting. Returns whether a
     * recording was sent. Off the main thread.
     */
    suspend fun oneNow(context: Context, origin: String, isPrivate: Boolean, now: () -> Long = System::currentTimeMillis): Boolean {
        val app = context.applicationContext
        val dao = TranscriptDatabase.get(app).transcriptDao()
        val name = dao.displayNamesFailedWith(CloudError.HTTP_OK_NEEDED)
            .firstOrNull { dao.requeueIfFailedWith(it, CloudError.HTTP_OK_NEEDED, now()) == 1 } ?: return false
        HttpOneRun.token.grant(origin, isPrivate, name)
        TranscriptionScheduler.requestNow(app, name, userRequested = true, service = TranscriptionService.CUSTOM)
        CallEndLog.record(app, SafeLine.of(CallEndLines.HTTP_OK_ONE_NOW))
        return true
    }
}
