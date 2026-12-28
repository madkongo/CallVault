/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import androidx.work.impl.model.WorkSpec
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * BabApps #576: the world every Robolectric test starts in (SharedStateReset), so a worker test that promotes does not read the real
 * Processor (no WorkManager in most of them) or send a real STOP.
 *
 * - Processor holds each running run's own WorkSpec instance until the run's entry is ENDING (its doWork is returning).
 * - The STOP probe is refused in the background with the record unlisted and the app not restricted: DOWN at once.
 * - The owed watcher runs at once (unconfined), so a run's end leaves nothing behind for the next test.
 */
internal object ForegroundTestWorld {

    private val specs = ConcurrentHashMap<UUID, WorkSpec>()

    /** Every promotion seam back to its default, then the permissive world. */
    fun reset() {
        ForegroundPromotion.resetForTest()
        specs.clear()
        installPermissive()
    }

    private fun installPermissive() {
        ForegroundServiceStop.runningSpec = { _, id ->
            if (ForegroundRegistry.entryForTest(id)?.ending == true) null else specs.getOrPut(id) { WorkSpec(id.toString(), "TestWorker") }
        }
        ForegroundServiceStop.send = { _, _ -> throw IllegalStateException("Not allowed to start service: app is in background (test world)") }
        ForegroundServiceStop.listedRead = { false }
        ForegroundServiceStop.restrictedRead = { false }
        ForegroundServiceStop.instanceUp = { false }
        ForegroundRegistry.watchScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    /**
     * Every first promotion is deferred: the probe's STOP is queued and the record stays listed, so it is never seen handled
     * (STOP_NOT_HANDLED). The clock jumps 2 s per read, so the attempt's budget runs out after a few polls.
     */
    fun deferEveryPromotion() {
        val now = AtomicLong()
        ForegroundPromotion.clock = { now.addAndGet(2_000L) }
        ForegroundServiceStop.send = { _, _ -> }
        ForegroundServiceStop.listedRead = { true }
    }

    /** Processor cannot be read in this process (a LinkageError): every promotion is NotPromoted(SEAM_MISSING). */
    fun seamMissing() {
        ForegroundServiceStop.runningSpec = { _, _ -> throw LinkageError("Processor changed (test world)") }
    }
}
