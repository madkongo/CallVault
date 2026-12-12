/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.baba.callvault.R
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines

/** The consumers that stop while the distribution is frozen (G09-A F2). A closed set, so the log line carries a word, never text. */
enum class FrozenConsumer { DRIVE_COPY, SYNC_SWEEP, TRANSCRIPTION_QUEUE, TRANSCRIPTION_RUN, CLIP_TRANSCRIPTION, SUMMARY, RETENTION, MERGE, SHARE, AFTERCALL_TIMEOUT_DELETE, UPLOAD_TOMBSTONE, TRASH_EMPTY }

/** Each acting consumer asks once per run: when it is true the consumer does nothing, and one line says which one waited. */
object FreezeGate {

    fun holds(context: Context, consumer: FrozenConsumer): Boolean {
        if (!DistributionFreeze.active(context)) return false
        runCatching { CallEndLog.record(context, SafeLine.of(LibraryLines.FROZEN_CONSUMER_SKIPPED, Arg.code(consumer))) }
        return true
    }

    /**
     * A tap on Share, Transcribe, Summarise or Join: the same gate, and the card's current row opens as a dialog (design 3.5). Only
     * when no dialog host is listening is the user told by a toast that nothing started.
     */
    fun heldForTap(context: Context, consumer: FrozenConsumer): Boolean {
        if (!holds(context, consumer)) return false
        if (FreezeTapRequests.offer(consumer)) return true
        val app = context.applicationContext
        Handler(Looper.getMainLooper()).post { Toast.makeText(app, R.string.g09_frozen_toast, Toast.LENGTH_LONG).show() }
        return true
    }
}
