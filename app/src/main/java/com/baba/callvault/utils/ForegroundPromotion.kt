/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The ONE owner of `setForeground` in the app (BabApps #576, ForegroundOnlyThroughPromotionGuardTest).
 *
 * **The race.** In WorkManager 2.10.0, `setForeground` completes once `Context.startForegroundService` has been called for
 * `SystemForegroundService`. That service's own `startForeground` runs later: `SystemForegroundDispatcher.onStartCommand`
 * (ACTION_START_FOREGROUND) -> `handleStartForeground` -> `TaskExecutor.executeOnTaskThread` (a database read on WorkManager's
 * task thread) -> `handleNotify` -> `Callback.startForeground`. A worker that returns before that makes the Processor send
 * ACTION_STOP_FOREGROUND, whose `handleStop` calls `Callback.stop` (`stopSelf`); a service started with `startForegroundService`
 * that stops before `startForeground` ends in ForegroundServiceDidNotStartInTimeException, which kills the app on Android 12+
 * (read from the 2.10.0 bytecode: `javap -c androidx.work.impl.foreground.SystemForegroundDispatcher`).
 *
 * **The rule.** A worker (1) does every quick early exit BEFORE its first [promote], and (2) runs its whole `doWork` inside
 * [settling], whose `finally` (every exit: a result, a throw, a cancellation) holds the return until the foreground notification
 * is on screen (so `startForeground` has run), for at most [MAX_SETTLE_MS] counted from the promotion, never for a run that
 * already lasted that long. A promotion that failed started no service, so nothing is waited for.
 *
 * One instance per worker run; fields are written by the worker's own coroutine only.
 */
internal class ForegroundPromotion(private val worker: CoroutineWorker) {

    /** The first successful promotion of this run: its notification id and when it was made. Null before one. */
    private var promotedId: Int? = null
    private var promotedAtMs = 0L

    /** Goes foreground with [info]. A failure (a refusal on Android 12+, a notification problem) is returned, never thrown. */
    suspend fun promote(info: ForegroundInfo): Result<Unit> {
        val outcome = runCatchingSuspend { worker.setForeground(info) }
        if (outcome.isSuccess && promotedId == null) {
            promotedId = info.notificationId
            promotedAtMs = clock()
        }
        return outcome
    }

    /** Runs [block] and, whatever way it ends, holds the return until the foreground start has settled. */
    suspend fun <T> settling(block: suspend () -> T): T = try {
        block()
    } finally {
        // NonCancellable: a cancelled run is exactly the one whose stop would beat the start.
        withContext(NonCancellable) { settle() }
    }

    private suspend fun settle() {
        val id = promotedId ?: return
        val context = worker.applicationContext
        while (true) {
            if (isShown(context, id)) return
            val left = MAX_SETTLE_MS - (clock() - promotedAtMs)
            if (left <= 0L) {
                AppLogger.w(TAG, "The foreground notification was not seen within ${MAX_SETTLE_MS}ms; returning")
                return
            }
            delay(minOf(POLL_MS, left))
        }
    }

    companion object {
        private const val TAG = "CV:ForegroundPromotion"

        /** The longest a worker's return is held after its promotion. Two main-looper hops and one database read take milliseconds. */
        const val MAX_SETTLE_MS = 3_000L
        const val POLL_MS = 50L

        /** Test seam: whether notification [id] is on screen. Unreadable counts as not yet (a bounded wait, never a skip). */
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var isShown: (Context, Int) -> Boolean = { context, id ->
            runCatching {
                context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { it.id == id } == true
            }.getOrDefault(false)
        }

        /** Test seam: the clock (elapsed realtime). */
        @androidx.annotation.VisibleForTesting
        @Volatile
        internal var clock: () -> Long = { SystemClock.elapsedRealtime() }

        @androidx.annotation.VisibleForTesting
        internal fun resetForTest() {
            isShown = { context, id ->
                runCatching {
                    context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { it.id == id } == true
                }.getOrDefault(false)
            }
            clock = { SystemClock.elapsedRealtime() }
        }
    }
}
