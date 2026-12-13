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
import androidx.work.impl.model.WorkSpec
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.MiscLines
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The world seams of the foreground start (BabApps #576 redesign r8): WorkManager's own STOP of its foreground service, Android's record of
 * that service, the background restriction, and WorkManager's Processor. Every one is a test seam, so the JVM tests run on a fake world.
 *
 * WorkManager 2.10.0 (`javap -c -constants` of SystemForegroundDispatcher and SystemForegroundService, pinned strictly in build.gradle.kts):
 * the action is `ACTION_STOP_FOREGROUND`, sent to `SystemForegroundService` (exactly `createStopForegroundIntent`); `handleStop` calls the
 * service's `stop()`, which calls `stopSelf()`. ForegroundServiceStopTest pins both against the library.
 */
internal object ForegroundServiceStop {

    /** SystemForegroundDispatcher.ACTION_STOP_FOREGROUND in WorkManager 2.10.0. */
    const val ACTION_STOP_FOREGROUND = "ACTION_STOP_FOREGROUND"

    /** The service the action is sent to. */
    const val SERVICE_CLASS = "androidx.work.impl.foreground.SystemForegroundService"

    /** WorkManager's own stop intent, built here so the action and the component are ours to pin. */
    fun stopIntent(context: Context): Intent = Intent().setClassName(context.packageName, SERVICE_CLASS).setAction(ACTION_STOP_FOREGROUND)

    /** Why the STOP was not queued: startService answered with no service (the silent-abort path, §8 F10). */
    class NotQueued : IllegalStateException("startService found no service to deliver the stop to")

    /** WorkManager's Processor cannot be read in this process (not initialised): the seam is missing for the process (D9). */
    class SeamMissing(cause: Throwable) : IllegalStateException("WorkManager's Processor cannot be read", cause)

    /**
     * Test seam: sends the stop. Throws when it was NOT queued: IllegalStateException (a background start of a service with no start
     * requested, §8 F10), SecurityException, or [NotQueued].
     */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var send: (Context, Intent) -> Unit = { context, intent -> context.startService(intent) ?: throw NotQueued() }

    /** What one send did: queued, refused in the background (a refusal proves no start is requested), or unknown. */
    sealed interface Sent {
        object Queued : Sent
        class Refused(val failure: Throwable) : Sent
        class Unknown(val failure: Throwable) : Sent
    }

    /** Sends the stop and says what it did. Never throws (a cancellation cannot happen here). */
    fun trySend(context: Context): Sent = try {
        send(context.applicationContext, stopIntent(context))
        Sent.Queued
    } catch (e: NotQueued) {
        Sent.Unknown(e)
    } catch (e: IllegalStateException) {
        Sent.Refused(e)
    } catch (e: SecurityException) {
        Sent.Unknown(e)
    } catch (e: RuntimeException) {
        Sent.Unknown(e)
    }

    /**
     * Test seam: whether Android lists the service's record for our process right now (`getRunningServices`: only a record attached to a
     * running process is listed, §8 F8). Null when it cannot be read (told by [listed]).
     */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var listedRead: (Context) -> Boolean? = ::defaultListed

    private fun defaultListed(context: Context): Boolean? {
        @Suppress("DEPRECATION")
        val services = context.getSystemService(android.app.ActivityManager::class.java)?.getRunningServices(Int.MAX_VALUE) ?: return null
        return services.any { it.service.packageName == context.packageName && it.service.className == SERVICE_CLASS }
    }

    /** Whether the record is listed; null (UNKNOWN, told once per process per failure) when the read failed. */
    fun listed(context: Context): Boolean? = try {
        listedRead(context).also { if (it == null) tellProbeUnreadable(context, IllegalStateException("no running-services answer")) }
    } catch (e: SecurityException) {
        tellProbeUnreadable(context, e)
        null
    } catch (e: RuntimeException) {
        tellProbeUnreadable(context, e)
        null
    }

    /** Test seam: whether the app is background-restricted ("Restricted" battery). Throws when it cannot be read. */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var restrictedRead: (Context) -> Boolean = { context ->
        context.getSystemService(android.app.ActivityManager::class.java)?.isBackgroundRestricted ?: throw IllegalStateException("no activity manager")
    }

    /** Whether the app is background-restricted; null (UNKNOWN, told) when it cannot be read. */
    fun restricted(context: Context): Boolean? = try {
        restrictedRead(context)
    } catch (e: RuntimeException) {
        tellProbeUnreadable(context, e)
        null
    }

    /**
     * Test seam: the WorkSpec instance WorkManager's Processor holds for the running run [UUID] (one instance per run, §8 F5), or null
     * when it holds none. Throws [SeamMissing] when WorkManager is not initialised, LinkageError when the library changed.
     */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var runningSpec: (Context, UUID) -> WorkSpec? = ::defaultRunningSpec

    @SuppressLint("RestrictedApi")
    private fun defaultRunningSpec(context: Context, id: UUID): WorkSpec? {
        val workManager = try {
            androidx.work.impl.WorkManagerImpl.getInstance(context.applicationContext)
        } catch (e: IllegalStateException) {
            throw SeamMissing(e)
        }
        return workManager.processor.getRunningWorkSpec(id.toString())
    }

    /** Test seam: whether WorkManager's foreground service instance is set (read only by the settle diagnostic and the app-start watch). */
    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var instanceUp: () -> Boolean = ::defaultInstanceUp

    @SuppressLint("RestrictedApi")
    private fun defaultInstanceUp(): Boolean = androidx.work.impl.foreground.SystemForegroundService.getInstance() != null

    private val told: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Once per process per failure class: a read or a send of the probe could not answer. */
    fun tellProbeUnreadable(context: Context, failure: Throwable) {
        AppLogger.w(TAG, "A foreground probe read could not answer: ${failure.javaClass.simpleName}")
        if (!told.add("unreadable:" + failure.javaClass.name)) return
        record(context, SafeLine.of(MiscLines.FOREGROUND_PROBE_UNREADABLE, Arg.failure(failure)))
    }

    /** Once per process per trigger: the orphan sweep sent a stop, and the record went (or not) [waitedMs] after it. */
    fun tellOrphanSent(context: Context, trigger: Enum<*>, waitedMs: Long) {
        if (!told.add("sent:" + trigger.name)) return
        record(context, SafeLine.of(MiscLines.FOREGROUND_ORPHAN_STOP_SENT, Arg.code(trigger), Arg.count(waitedMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())))
    }

    /** Once per process: the orphan sweep's stop was refused in the background ([failure]). */
    fun tellOrphanRefused(context: Context, failure: Throwable) {
        AppLogger.w(TAG, "The orphan stop was refused: ${failure.javaClass.simpleName}")
        if (!told.add("refused")) return
        record(context, SafeLine.of(MiscLines.FOREGROUND_ORPHAN_STOP_REFUSED, Arg.failure(failure)))
    }

    private fun record(context: Context, line: SafeLine) {
        runCatching { CallEndLog.record(context, line) }.onFailure { AppLogger.w(TAG, "A foreground probe line was not written: ${it.javaClass.simpleName}") }
    }

    private const val TAG = "CV:ForegroundServiceStop"

    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() {
        send = { context, intent -> context.startService(intent) ?: throw NotQueued() }
        listedRead = ::defaultListed
        restrictedRead = { context ->
            context.getSystemService(android.app.ActivityManager::class.java)?.isBackgroundRestricted ?: throw IllegalStateException("no activity manager")
        }
        runningSpec = ::defaultRunningSpec
        instanceUp = ::defaultInstanceUp
        told.clear()
    }
}
