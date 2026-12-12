/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.aftercall

import com.baba.callvault.utils.safelog.templates.CallLines
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.data.AfterCallPrefs
import com.baba.callvault.data.setAfterCallBackupWhileWaiting
import com.baba.callvault.data.isAfterCallBackupWhileWaiting
import com.baba.callvault.data.setAfterCallUnansweredHours
import com.baba.callvault.data.getAfterCallUnansweredHours
import android.content.Context
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.AppPreferences.AfterCallMode
import com.baba.callvault.utils.AppLogger

/**
 * Writes "When a call ends" for the Settings row and the wizard alike, so both apply the same rule: going
 * back to Keep keeps every recording still waiting for an answer. A question the user is no longer being
 * asked must not leave its recording with no Drive copy and no transcript.
 */
object AfterCallSettings {

    private const val TAG = "CV:AfterCall"

    private val serial = kotlinx.coroutines.sync.Mutex()

    /**
     * Runs a settings change on the process scope, one at a time: two quick taps must not read each other's half-written before and
     * after (the stricter check compares them). A failure is logged, never swallowed.
     */
    fun launchSerialised(block: () -> Unit) {
        com.baba.callvault.ProcessScope.scope.launch {
            serial.withLock { runCatching(block).onFailure { AppLogger.w(TAG, "A timeout setting change failed: ${it.javaClass.simpleName}") } }
        }
    }

    /** Stores [mode]; on Keep, keeps the waiting recordings on a background thread — only if there are any. */
    fun setMode(context: Context, mode: AfterCallMode) {
        val app = context.applicationContext
        AppPreferences(app).setAfterCallMode(mode)
        if (mode != AfterCallMode.KEEP || AfterCallDecisions.pendingNames(app).isEmpty()) return
        Thread { keepWaiting(app) }.apply { isDaemon = true; name = "cv-after-call-keep-all" }.start()
    }

    /** Blocking: keeps every recording still waiting. Returns how many. */
    internal fun keepWaiting(context: Context): Int = runCatching {
        AfterCallDecision.keepAll(context).also { if (it > 0) AppLogger.i(TAG, "Back to Keep: kept $it waiting recording(s)") }
    }.getOrElse {
        AppLogger.w(TAG, "Could not keep the waiting recordings: ${it.message}")
        0
    }

    /**
     * Stores "If I don't answer" and "Decide after" together, then makes every call already waiting follow it (M3): a stricter Delete
     * (Delete turned on, or a shorter period while Delete is on) stamps `since`, so calls waiting now get the full new period from
     * this moment, never less; every held check is re-scheduled with REPLACE; every waiting question is posted again through the
     * C176-safe path, so one swiped away stays swiped and one answered meanwhile is not asked again. Blocking: call off the main thread.
     */
    fun setUnanswered(context: Context, choice: AppPreferences.AfterCallUnanswered, hours: Int) {
        val app = context.applicationContext
        val prefs = AppPreferences(app)
        val before = AfterCallPolicy.effectiveChoice(prefs.getAfterCallUnanswered(), prefs.getAfterCallUnansweredHours(), prefs.isAfterCallBackupWhileWaiting())
        val safeHours = AfterCallPolicy.delayHoursOf(hours)
        val after = AfterCallPolicy.effectiveChoice(choice, safeHours, prefs.isAfterCallBackupWhileWaiting())
        // `since` is committed to disk BEFORE the stricter setting lands: a crash in between leaves a clock that only delays a delete.
        if (isStricter(before, after)) AfterCallPrefs.setSinceMs(app, System.currentTimeMillis())
        // The choice and the period go in ONE edit, so no reader ever sees a new choice with the old period.
        val saved = settingsWriter(prefs, mapOf("after_call_unanswered" to choice.key, "after_call_unanswered_hours" to safeHours))
        if (!saved) {
            // Not stored: the old setting stands, so nothing is re-scheduled on a choice the next reader will not see. A `since` stamped
            // above only delays a delete (the safe direction).
            AppLogger.w(TAG, "The timeout setting could not be saved; the waiting calls keep the old setting")
            com.baba.callvault.system.diagnostics.CallEndLog.record(app, SafeLine.of(CallLines.AFTERCALL_SETTING_NOT_SAVED))
            return
        }
        rescheduleAndRepost(app)
    }

    /** Writes the timeout pair in one edit; false when it did not land. A seam so a test can stand in for a failed write. */
    @androidx.annotation.VisibleForTesting
    internal var settingsWriter: (AppPreferences, Map<String, Any>) -> Boolean = { prefs, values -> prefs.applySettings(values) }

    private val IMPORT_KEYS = setOf("after_call_unanswered", "after_call_unanswered_hours", "after_call_backup_while_waiting")

    /**
     * A settings import (or a restore) is about to write [toWrite] over [stored]. When it touches the timeout and makes the delete
     * stricter, `since` is committed FIRST, so calls already waiting get the full new period from now, exactly as a tap in the settings
     * does (round 2, M2). Returns whether any timeout key is touched: the caller re-schedules after the write ([afterImport]).
     */
    fun beforeImport(context: Context, stored: Map<String, Any?>, toWrite: Map<String, Any>): Boolean {
        if (toWrite.keys.none { it in IMPORT_KEYS }) return false
        fun effective(values: Map<String, Any?>) = AfterCallPolicy.effectiveChoice(
            AppPreferences.AfterCallUnanswered.fromKey(values["after_call_unanswered"] as? String),
            values["after_call_unanswered_hours"] as? Int ?: AfterCallPrefs.DEFAULT_HOURS,
            values["after_call_backup_while_waiting"] as? Boolean ?: AfterCallPrefs.DEFAULT_BACKUP_WHILE_WAITING,
        )
        if (isStricter(effective(stored), effective(stored + toWrite))) AfterCallPrefs.setSinceMs(context.applicationContext, System.currentTimeMillis())
        return true
    }

    /** After an import wrote the timeout keys: every held check follows the new setting now, not at the next app start (round 2, M6). */
    fun afterImport(context: Context) {
        val app = context.applicationContext
        importRunner { rescheduleAndRepost(app) }
    }

    /** Runs the re-schedule after an import. A seam so a test can run it inline. */
    @androidx.annotation.VisibleForTesting
    internal var importRunner: (() -> Unit) -> Unit = { launchSerialised(it) }

    /** True when [after] deletes where [before] did not, or deletes sooner. */
    internal fun isStricter(before: AfterCallPolicy.Effective, after: AfterCallPolicy.Effective): Boolean {
        val deletes = AppPreferences.AfterCallUnanswered.DELETE_AFTER_24H
        if (after.choice != deletes) return false
        return before.choice != deletes || after.hours < before.hours
    }

    /**
     * Back up waiting calls right away. Turning it OFF cancels copies that have not started and clears their routed mark (a copy
     * already running finishes: that call is on Drive and is described so); turning it ON routes every held call that was not
     * routed. Either way the questions are asked again with the right words. Blocking: call off the main thread.
     */
    fun setBackupWhileWaiting(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        val prefs = AppPreferences(app)
        prefs.setAfterCallBackupWhileWaiting(enabled)
        var cancelled = 0
        var routed = 0
        AfterCallDecisions.all(app).filterNot { it.deleteRequested }.forEach { held ->
            if (!enabled) {
                // The details file's copy too: a held call with backup off must not leave anything on Drive.
                com.baba.callvault.system.storage.StorageRouter.cancelCopyIfNotStarted(app, com.baba.callvault.system.interop.MetadataSidecar.sidecarNameFor(held.displayName))
                if (com.baba.callvault.system.storage.StorageRouter.cancelCopyIfNotStarted(app, held.displayName)) {
                    AfterCallDecisions.setDriveRouted(app, held.displayName, routed = false)
                    cancelled++
                }
            } else if (!held.driveRouted &&
                AfterCallDecision.routeAtCallEnd(app, held.uri, held.displayName, held.mimeType, isHeld = true)
            ) {
                routed++
            }
        }
        com.baba.callvault.system.diagnostics.CallEndLog.record(
            app,
            SafeLine.of(
                CallLines.AFTERCALL_BACKUP_SWITCH,
                Arg.flag(enabled), Arg.count(cancelled), Arg.count(routed),
            ),
        )
        rescheduleAndRepost(app)
    }

    private fun rescheduleAndRepost(context: Context) {
        runCatching {
            val effective = AfterCallDecision.effectiveChoice(context)
            val now = System.currentTimeMillis()
            AfterCallDecisions.all(context).forEach { entry ->
                if (effective.choice == AppPreferences.AfterCallUnanswered.WAIT) {
                    AfterCallWork.cancelUnansweredCheck(context, entry.displayName)
                } else if (!AfterCallWork.scheduleUnansweredCheck(context, entry.displayName, AfterCallPolicy.remainingUnansweredDelayMs(entry.askedAt, now, effective.delayMs), replace = true)) {
                    AppLogger.w(TAG, "Could not re-schedule a held recording's check; the next start will")
                }
            }
            AfterCallDecision.askByNotification(context)
        }.onFailure { AppLogger.w(TAG, "Could not re-schedule the waiting recordings: ${it.javaClass.simpleName}") }
    }
}
