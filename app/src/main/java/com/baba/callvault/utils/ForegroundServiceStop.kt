/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MiscLines
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The STOP that [ForegroundPromotion] sends itself to an ORPHANED WorkManager foreground service (BabApps #576 round 5): the instance is
 * up, no run of ours holds it, and no STOP of ours is coming. The instance is nulled only in the service's `stop()`, never in `onDestroy`,
 * so it stays up for good after a STOP that Processor swallowed, a START_REDELIVER_INTENT restart after a crash, or a service the system
 * stopped before it went foreground. Waiting for it would defer every promotion for ever; sending WorkManager's own STOP brings it down.
 *
 * WorkManager 2.10.0 (`javap -c -constants` of SystemForegroundDispatcher and SystemForegroundService): the action is
 * `ACTION_STOP_FOREGROUND`, sent to `SystemForegroundService` (exactly `createStopForegroundIntent`); `handleStop` calls the service's
 * `stop()`. ForegroundServiceStopTest pins both against the library, so a WorkManager bump fails the build.
 */
internal object ForegroundServiceStop {

    /** SystemForegroundDispatcher.ACTION_STOP_FOREGROUND in WorkManager 2.10.0. */
    const val ACTION_STOP_FOREGROUND = "ACTION_STOP_FOREGROUND"

    /** The service the action is sent to. */
    const val SERVICE_CLASS = "androidx.work.impl.foreground.SystemForegroundService"

    /** WorkManager's own stop intent, built here so the action and the component are ours to pin. */
    fun stopIntent(context: Context): Intent = Intent().setClassName(context.packageName, SERVICE_CLASS).setAction(ACTION_STOP_FOREGROUND)

    /** Why the STOP was not queued: startService answered with no service. */
    class NotQueued : IllegalStateException("startService found no service to deliver the stop to")

    /**
     * Test seam: sends the stop. Throws when it was NOT queued: IllegalStateException (a background start of a service that is not
     * started), SecurityException, or [NotQueued].
     */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var send: (Context, Intent) -> Unit = { context, intent -> context.startService(intent) ?: throw NotQueued() }

    /** Sends the stop. Null when it was queued; the failure when it was not (a cancellation is never caught here: none can happen). */
    fun trySend(context: Context): Throwable? = try {
        send(context.applicationContext, stopIntent(context))
        null
    } catch (e: IllegalStateException) {
        e
    } catch (e: SecurityException) {
        e
    }

    /** What the drain found: every task queued before our marker ran, the wait ran out, or it could not be made at all. */
    enum class Drain { DONE, TIMED_OUT, UNAVAILABLE }

    /**
     * Test seam: waits, at most [timeoutMs], until WorkManager's serial task executor has run a marker queued now. Every run of ours that
     * returned before this call had its result handled on that executor before the marker, and its `Processor.onExecuted` (which sends
     * its STOP) is then already posted to the main thread, ahead of our STOP's `onStartCommand`.
     */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var drain: suspend (Context, Long) -> Drain = ::defaultDrain

    @SuppressLint("RestrictedApi")
    private suspend fun defaultDrain(context: Context, timeoutMs: Long): Drain {
        val marker = CompletableDeferred<Unit>()
        val queued = try {
            androidx.work.impl.WorkManagerImpl.getInstance(context.applicationContext).workTaskExecutor.serialTaskExecutor.execute { marker.complete(Unit) }
            true
        } catch (e: IllegalStateException) {
            tellDrainUnavailable(context, e)
            false
        } catch (e: LinkageError) {
            tellDrainUnavailable(context, e)
            false
        }
        if (!queued) return Drain.UNAVAILABLE
        return if (withTimeoutOrNull(timeoutMs) { marker.await() } != null) Drain.DONE else Drain.TIMED_OUT
    }

    /**
     * Test seam: whether Android holds a record of the service (created, started, or with a start pending). Null when it cannot be read.
     * `getRunningServices` is deprecated for other apps' services but still returns the caller's own (API docs, Android 8+).
     */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var recordPresent: (Context) -> Boolean? = ::defaultRecordPresent

    private fun defaultRecordPresent(context: Context): Boolean? = try {
        @Suppress("DEPRECATION")
        context.getSystemService(android.app.ActivityManager::class.java)?.getRunningServices(Int.MAX_VALUE)
            ?.any { it.service.packageName == context.packageName && it.service.className == SERVICE_CLASS }
            .also { if (it == null) tellRecordUnreadable(context, null) }
    } catch (e: SecurityException) {
        tellRecordUnreadable(context, e)
        null
    }

    private fun tellRecordUnreadable(context: Context, failure: Throwable?) {
        AppLogger.w(TAG, "The running-services list cannot be read: ${failure?.javaClass?.simpleName ?: "no answer"}")
        if (!told.add("record")) return
        record(context, SafeLine.of(MiscLines.FOREGROUND_ORPHAN_RECORD_UNREADABLE, Arg.failure(failure ?: IllegalStateException("no answer"))))
    }

    /** What the instance read right after a refused stop. */
    enum class ReadAfter { UP, DOWN, UNREADABLE }

    private val told: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Once per process: a stop was sent and the service went down [waitedMs] after it. */
    fun tellSent(context: Context, waitedMs: Long) {
        if (!told.add("sent")) return
        record(context, SafeLine.of(MiscLines.FOREGROUND_ORPHAN_STOP_SENT, Arg.count(waitedMs.toInt())))
    }

    /** Once per process: the stop could not be sent ([failure]); the instance read [after] right after. */
    fun tellRefused(context: Context, failure: Throwable, after: ReadAfter) {
        AppLogger.w(TAG, "The orphan stop could not be sent: ${failure.javaClass.simpleName}; the service read $after after it")
        if (!told.add("refused")) return
        record(context, SafeLine.of(MiscLines.FOREGROUND_ORPHAN_STOP_REFUSED, Arg.failure(failure), Arg.code(after)))
    }

    private fun tellDrainUnavailable(context: Context, failure: Throwable) {
        AppLogger.w(TAG, "WorkManager's task executor cannot be reached: ${failure.javaClass.simpleName}")
        if (!told.add("drain")) return
        record(context, SafeLine.of(MiscLines.FOREGROUND_ORPHAN_DRAIN_UNAVAILABLE, Arg.failure(failure)))
    }

    private fun record(context: Context, line: SafeLine) {
        runCatching { CallEndLog.record(context, line) }.onFailure { AppLogger.w(TAG, "An orphan stop line was not written: ${it.javaClass.simpleName}") }
    }

    private const val TAG = "CV:ForegroundServiceStop"

    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() {
        send = { context, intent -> context.startService(intent) ?: throw NotQueued() }
        drain = ::defaultDrain
        recordPresent = ::defaultRecordPresent
        told.clear()
    }
}
