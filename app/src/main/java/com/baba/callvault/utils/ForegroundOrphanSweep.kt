/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The orphan rule (BabApps #576 redesign r8, §1 S10, S11 and D8): a WorkManager foreground service left up with no run of ours (a system
 * restart into a new process, a swallowed STOP, a late NOTIFY) gets one STOP probe of our own. It runs at last-run-end (the owed watcher,
 * S9), from the app-start watch ([watchAppStart]), and inside every first promotion's probe. It decides no START.
 */
internal object ForegroundOrphanSweep {

    /** What started the sweep; the always-on line names it. */
    enum class Trigger { APP_START, LAST_RUN_END }

    /** The run's own cleanup STOP can still be pending. Give it a poll before checking again under the lock. */
    suspend fun sweep(context: Context, trigger: Trigger): ForegroundDownProbe.Report? {
        if (trigger == Trigger.LAST_RUN_END) {
            if (ForegroundServiceStop.listed(context) != true) return null
            delay(ForegroundPromotion.POLL_MS)
        }
        val lock = ForegroundPromotion.promotionLock
        withTimeoutOrNull(ForegroundPromotion.ATTEMPT_BUDGET_MS) { lock.lock() } ?: return null
        val observe = try {
            if (!ForegroundRegistry.isEmpty() || ForegroundServiceStop.listed(context) != true) return null
            ForegroundDownProbe.begin(context, ForegroundPromotion.clock() + ForegroundPromotion.ATTEMPT_BUDGET_MS)
        } finally {
            lock.unlock()
        }
        // No more sends. The report is diagnostic only and cannot authorize another run's START.
        return observe().also { tell(context, trigger, it) }
    }

    private enum class ResultCode { DOWN, RESTRICTED }

    private fun tell(context: Context, trigger: Trigger, report: ForegroundDownProbe.Report) {
        report.refusal?.let { ForegroundServiceStop.tellOrphanRefused(context, it) }
        if (report.queued == 0) return
        val code = when (val outcome = report.outcome) {
            ForegroundDownProbe.Outcome.Down -> ResultCode.DOWN
            ForegroundDownProbe.Outcome.Restricted -> ResultCode.RESTRICTED
            is ForegroundDownProbe.Outcome.Defer -> outcome.cause
        }
        ForegroundServiceStop.tellOrphanSent(context, trigger, ForegroundPromotion.clock() - report.firstSentAtMs, code)
    }

    /**
     * S10: from Application.onCreate (main process), reads WorkManager's static every ORPHAN_POLL_MS for at most ORPHAN_WATCH_MS. A restarted
     * orphan sets it in onCreate and never clears it (§8 F28): the first non-null read with an empty registry sweeps (APP_START). A run of
     * ours in the registry ends the watch (its own end sweeps). An unreadable static ends the watch with a line (D9).
     */
    fun watchAppStart(context: Context, scope: CoroutineScope): Job = scope.launch {
        val deadline = ForegroundPromotion.clock() + ForegroundPromotion.ORPHAN_WATCH_MS
        while (ForegroundRegistry.isEmpty()) {
            val up = try {
                ForegroundServiceStop.instanceUp()
            } catch (e: LinkageError) {
                ForegroundServiceStop.tellProbeUnreadable(context, e)
                return@launch
            }
            if (up) {
                sweep(context, Trigger.APP_START)
                return@launch
            }
            if (ForegroundPromotion.clock() >= deadline) return@launch
            delay(ForegroundPromotion.ORPHAN_POLL_MS)
        }
    }
}
