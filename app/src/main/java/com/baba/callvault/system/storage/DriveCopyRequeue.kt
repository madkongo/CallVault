/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DriveLines
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * The durable requeue after the "unmetered Wi-Fi only" setting changes (G16 §4.1, M6, binding: rebuilt from the CATALOG, never read
 * back from WorkManager input). Off the main thread:
 *  1. [SyncScheduler.apply]: the sweep and the catch-up get requests with the new network rule (it is in their signatures);
 *  2. the ENQUEUED copies tagged [StorageRouter.COPY_TAG] are cancelled; a RUNNING copy finishes;
 *  3. the catch-up runs now with no minimum age and no back-off, and queues every own call that still has no Drive copy again, with
 *     the new rule.
 */
object DriveCopyRequeue {
    private const val READ_TIMEOUT_SECONDS = 10L

    /**
     * The ids to cancel: the ENQUEUED (and BLOCKED) audio copies only. A RUNNING copy is left to finish; a sidecar copy is left queued
     * (round 2, M1): the catch-up rebuilds audio and the sidecars of the audio it re-queues, never the sidecar of a recording already in
     * Drive, so a cancelled one would never reach Drive. A sidecar is a few kilobytes; it keeps the rule it was queued under.
     */
    internal fun idsToCancel(infos: List<WorkInfo>): List<UUID> =
        infos.filter { (it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED) && StorageRouter.SIDECAR_TAG !in it.tags }.map { it.id }

    /** Never on the main thread (a bounded WorkManager read). Never throws. */
    fun applyNetwork(context: Context) {
        runCatching { SyncScheduler.apply(context) }
        val wm = WorkManager.getInstance(context)
        val infos = runCatching { wm.getWorkInfosByTag(StorageRouter.COPY_TAG).get(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS) }.getOrNull()
        val cancel = infos?.let(::idsToCancel).orEmpty()
        cancel.forEach { runCatching { wm.cancelWorkById(it) } }
        runCatching { DriveCatchUpWorker.runNow(context, minAgeMs = 0L, ignoreBackoff = true) }
        UsbDebuggingEvents.record(
            context,
            SafeLine.of(
                DriveLines.REQUEUE_NETWORK_RULE, Arg.line(DriveNetworkRule.signatureLine(context)), Arg.count(cancel.size),
                DriveLogArgs.word(if (infos == null) DriveLines.REQUEUE_QUEUE_UNREADABLE else DriveLines.W_EMPTY),
            ),
        )
    }
}
