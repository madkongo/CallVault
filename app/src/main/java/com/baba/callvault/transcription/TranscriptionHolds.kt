/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.transcription.TranscriptionParking.HoldReason
import com.baba.callvault.transcription.TranscriptionParking.Parked
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.TimeUnit

/**
 * A yielded run is HELD, not polled by back-off (G10 §4.2, #369, M6): [TranscriptionParking] keeps what is needed to build
 * the request again, the worker returns success, the row stays QUEUED (§3.4 keeps it through the record), and an event
 * releases it.
 *
 * | Reason | Event release | Fixed fallback | Constraint while held |
 * |---|---|---|---|
 * | CALL | the call-end kick; the audio mode back to NORMAL | [HELD_CHECK_WORK_NAME], one-time, 15 min initial delay, KEEP; re-checks and re-queues itself while a CALL or HOT hold remains | no work exists |
 * | HOT | the thermal listener below SEVERE | the same check | no work exists |
 * | SAVER | Saver off (a context receiver, only while a Saver hold exists); app start; call end | the request is queued again needing a charger: zero wakes until one | charging |
 * | MOBILE_DATA | unchanged (audit #16, [TranscriptionScheduler.releaseParkedNow]) | unchanged | unmetered |
 *
 * The periodic sweep writes no record (§3.4 r2 L2): its CALL and HOT holds use [TranscriptionScheduler.enqueueSweepRetry]
 * (15 min, KEEP), its SAVER hold [SWEEP_RETRY_CHARGER_WORK_NAME] (REPLACE, charger). Saver off swaps the charger retry for a
 * plain one.
 *
 * An event release re-queues its reason's runs unconditionally: the worker reads [RunYield] again at its start and holds
 * again if the reason is still there, so an event can never leave a run waiting for a later one. The fallback check and the
 * app start release only what would not yield now, so a long call costs ≤ 4 checks an hour and no model load.
 * 📐 Per day: a CALL hold 1 kick per call end + ≤ 4 checks per hour while held; HOT the same; SAVER 0 until a charger or
 * Saver off. Each check is one prefs read and the ≤ 7 binder reads of [RunYield].
 */
internal object TranscriptionHolds {

    private const val TAG = "CV:TranscriptionHolds"

    /** The fixed fallback (§4.2): one-time, initial delay [HELD_CHECK_DELAY_MINUTES], never a back-off. */
    const val HELD_CHECK_WORK_NAME = "cv_transcription_held_check"
    const val HELD_CHECK_DELAY_MINUTES = 15L

    /** The sweep's Saver-held retry: its own name, REPLACE, a charger required (§4.2). */
    const val SWEEP_RETRY_CHARGER_WORK_NAME = "cv_transcription_sweep_retry_charger"

    fun holdReasonOf(reason: YieldReason): HoldReason = when (reason) {
        YieldReason.CALL -> HoldReason.CALL
        YieldReason.HOT -> HoldReason.HOT
        YieldReason.SAVER -> HoldReason.SAVER
    }

    /**
     * Holds the run [parked] describes for [reason]. [periodic]: the nightly sweep, which writes no record (§3.4 r2 L2). Off
     * the main thread (prefs commit, WorkManager enqueue). Never throws: a hold that cannot be written is logged, and the
     * caller's run is then lost to nothing but its row, which §3.4 releases and the next sweep or tap picks again.
     */
    fun hold(context: Context, parked: Parked, reason: YieldReason, periodic: Boolean) {
        val app = context.applicationContext
        runCatching {
            if (periodic) {
                TranscriptionScheduler.enqueueSweepRetry(app, onCharger = reason == YieldReason.SAVER)
                if (reason == YieldReason.SAVER) Listeners.armSaver(app, sweep = true)
            } else {
                rehold(app, parked.copy(holdReason = holdReasonOf(reason), storageKey = null))
            }
        }.onFailure {
            AppLogger.w(TAG, "A held run could not be recorded: ${it.javaClass.simpleName}")
            CallEndLog.record(app, "transcription hold not recorded: ${CallEndLog.describe(it)}")
        }
    }

    /** Writes a held record as it is (a hold, or a rename of one) and arms its release. */
    fun rehold(context: Context, held: Parked) {
        val app = context.applicationContext
        TranscriptionParking.park(app, held)
        when (held.holdReason) {
            // Queued at once, needing a charger: a charger starts it with no wake before (§4.2).
            HoldReason.SAVER -> {
                TranscriptionScheduler.enqueueParked(app, held, forceCharging = true)
                Listeners.armSaver(app, sweep = false)
            }
            HoldReason.CALL -> {
                scheduleHeldCheck(app, ExistingWorkPolicy.KEEP)
                Listeners.armMode(app)
            }
            HoldReason.HOT -> {
                scheduleHeldCheck(app, ExistingWorkPolicy.KEEP)
                Listeners.armThermal(app)
            }
            HoldReason.MOBILE_DATA -> Unit
        }
    }

    /** Test seam: the held check's enqueue (its policy is the only thing a test needs to tell apart). */
    @androidx.annotation.VisibleForTesting
    internal var heldCheckEnqueue: (Context, ExistingWorkPolicy) -> Unit = { context, policy ->
        val request = OneTimeWorkRequestBuilder<TranscriptionHeldCheckWorker>()
            .setInitialDelay(HELD_CHECK_DELAY_MINUTES, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(HELD_CHECK_WORK_NAME, policy, request)
    }

    /** KEEP from a hold (a check already waiting stays); APPEND_OR_REPLACE from the check itself, which is still RUNNING. */
    fun scheduleHeldCheck(context: Context, policy: ExistingWorkPolicy) {
        runCatching { heldCheckEnqueue(context.applicationContext, policy) }
            .onFailure { AppLogger.w(TAG, "The held-run check could not be queued: ${it.javaClass.simpleName}") }
    }

    /** What ended a hold. */
    enum class Trigger { CALL_END, COOLED, SAVER_OFF, APP_START, HELD_CHECK }

    /** Test seam: whether a held run of [kind] would still yield now (the fallback and app-start re-check). */
    @androidx.annotation.VisibleForTesting
    internal var yieldsNow: (Context, RunKind) -> YieldReason? = { context, kind -> RunYield.Watch(kind).reason(context) }

    /** Test seam: whether Battery Saver still holds (Saver on and no charger); null when unread. */
    @androidx.annotation.VisibleForTesting
    internal var saverStillHolds: (Context) -> Boolean? = { context ->
        RunYield.reader(context, true).let { r -> if (r.saver == null) null else r.saver == true && r.charging == false }
    }

    /**
     * Releases the held runs [trigger] ends: each is queued again under the current rules (REPLACE under its own unique
     * name) and its record removed. Returns how many. Off the main thread; never throws.
     */
    fun release(context: Context, trigger: Trigger): Int {
        val app = context.applicationContext
        val held = runCatching { TranscriptionParking.all(app) }.getOrNull()?.filter { it.holdReason != HoldReason.MOBILE_DATA }
            ?: return 0.also { AppLogger.w(TAG, "Held runs not released: the store could not be read") }
        val saverHolds = held.any { it.holdReason == HoldReason.SAVER } || Listeners.sweepOnCharger
        // Read once per release, only when a Saver hold may be due by it. The Saver broadcast fires both ways and is not read
        // on the main thread, so SAVER_OFF reads it here too: released unless Saver is READ still on (unread releases; the
        // worker reads it again at its start).
        val saverOver = when {
            !saverHolds -> false
            trigger == Trigger.SAVER_OFF -> saverStillHolds(app) != true
            else -> saverStillHolds(app) == false
        }
        if (saverOver && Listeners.sweepOnCharger) swapChargerSweep(app)
        var released = 0
        for (record in held) {
            val due = when (trigger) {
                Trigger.CALL_END -> record.holdReason == HoldReason.CALL || (record.holdReason == HoldReason.SAVER && saverOver)
                Trigger.COOLED -> record.holdReason == HoldReason.HOT
                Trigger.SAVER_OFF -> record.holdReason == HoldReason.SAVER && saverOver
                Trigger.APP_START, Trigger.HELD_CHECK ->
                    if (record.holdReason == HoldReason.SAVER) saverOver else yieldsNow(app, kindOf(record)) == null
            }
            if (!due) continue
            if (runCatching { releaseOne(app, record) }.onFailure {
                    AppLogger.w(TAG, "A held run could not be queued again: ${it.javaClass.simpleName}")
                }.isSuccess) released++
        }
        if (released > 0) CallEndLog.record(app, "transcription held runs released: $released ($trigger)")
        rearm(app)
        return released
    }

    /** Queued first, then forgotten: a process death in between leaves the record, which the next release queues again. */
    private fun releaseOne(context: Context, record: Parked) {
        TranscriptionScheduler.enqueueParked(context, record.copy(holdReason = HoldReason.MOBILE_DATA))
        TranscriptionParking.clear(context, record.key)
    }

    /** The sweep's charger retry is swapped for a plain one once Saver is off (§4.2). */
    private fun swapChargerSweep(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(SWEEP_RETRY_CHARGER_WORK_NAME)
        TranscriptionScheduler.enqueueSweepRetry(context)
        Listeners.sweepOnCharger = false
    }

    /**
     * The fallback check's body: releases what would not yield now, then queues itself again while a CALL or HOT hold
     * remains (a Saver hold waits on its charger constraint and its receiver, with no check). Returns whether one remains.
     */
    fun check(context: Context): Boolean {
        release(context, Trigger.HELD_CHECK)
        val remaining = runCatching { TranscriptionParking.all(context) }.getOrNull()
        // Unreadable: checked again, never dropped (Q35: no silent give-up).
        val stillHeld = remaining == null || remaining.any { it.holdReason == HoldReason.CALL || it.holdReason == HoldReason.HOT }
        if (stillHeld) scheduleHeldCheck(context, ExistingWorkPolicy.APPEND_OR_REPLACE)
        return stillHeld
    }

    /** The app-start re-check (§4.2): a process death may have missed an event. Releases what is due, re-arms the rest. */
    fun onAppStart(context: Context) {
        // The sweep's Saver-held retry writes no record: a new process finds it in WorkManager (UNREAD: left to its charger).
        val chargerSweep = TranscriptionWorkList.byUniqueName(context, SWEEP_RETRY_CHARGER_WORK_NAME)
        if (chargerSweep?.any { !it.state.isFinished } == true) Listeners.armSaver(context, sweep = true)
        release(context, Trigger.APP_START)
        val remaining = runCatching { TranscriptionParking.all(context) }.getOrNull().orEmpty()
        if (remaining.any { it.holdReason == HoldReason.CALL || it.holdReason == HoldReason.HOT }) {
            scheduleHeldCheck(context, ExistingWorkPolicy.KEEP)
        }
    }

    private fun kindOf(record: Parked): RunKind = when {
        record.displayName == null -> RunKind.SWEEP
        record.afterCall -> RunKind.AFTER_CALL
        else -> RunKind.TAP
    }

    /** Listeners exist only while a hold of their kind does: armed by a hold or the app start, disarmed by a release. */
    private fun rearm(context: Context) {
        val held = runCatching { TranscriptionParking.all(context) }.getOrNull() ?: return
        if (held.none { it.holdReason == HoldReason.HOT }) Listeners.disarmThermal(context) else Listeners.armThermal(context)
        if (held.none { it.holdReason == HoldReason.CALL }) Listeners.disarmMode(context) else Listeners.armMode(context)
        if (held.none { it.holdReason == HoldReason.SAVER } && !Listeners.sweepOnCharger) Listeners.disarmSaver(context)
        else Listeners.armSaver(context, sweep = false)
    }

    /** The in-process release listeners. Each trigger only enqueues the kick job; the release runs there, off main. */
    internal object Listeners {
        /** The callbacks only enqueue the kick job (no I/O), so they run on the main executor, not a thread of their own. */
        private fun executor(context: Context) = ContextCompat.getMainExecutor(context)

        @Volatile private var thermal: PowerManager.OnThermalStatusChangedListener? = null
        @Volatile private var saver: BroadcastReceiver? = null
        /** An AudioManager.OnModeChangedListener (API 31), kept as Any so this object loads on API 30. */
        @Volatile private var mode: Any? = null

        /** A Saver-held sweep retry exists (it writes no record, so this process remembers it). */
        @Volatile var sweepOnCharger: Boolean = false

        val thermalArmed: Boolean get() = thermal != null
        val saverArmed: Boolean get() = saver != null

        @Synchronized
        fun armThermal(context: Context) {
            if (thermal != null) return
            val app = context.applicationContext
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                if (status < PowerManager.THERMAL_STATUS_SEVERE) TranscriptionKick.request(app, TranscriptionKick.Reason.COOLED)
            }
            runCatching { app.getSystemService(PowerManager::class.java)?.addThermalStatusListener(executor(app), listener) }
                .onSuccess { thermal = listener }
                .onFailure { AppLogger.w(TAG, "The thermal listener could not be added: ${it.javaClass.simpleName}; the 15 min check covers it") }
        }

        @Synchronized
        fun disarmThermal(context: Context) {
            val listener = thermal ?: return
            runCatching { context.applicationContext.getSystemService(PowerManager::class.java)?.removeThermalStatusListener(listener) }
            thermal = null
        }

        @Synchronized
        fun armSaver(context: Context, sweep: Boolean) {
            if (sweep) sweepOnCharger = true
            if (saver != null) return
            val app = context.applicationContext
            val receiver = object : BroadcastReceiver() {
                // On the main thread: only an enqueue here; whether Saver is now off is read in the kick job.
                override fun onReceive(c: Context, intent: Intent) {
                    TranscriptionKick.request(app, TranscriptionKick.Reason.SAVER_OFF)
                }
            }
            runCatching {
                ContextCompat.registerReceiver(
                    app, receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED,
                )
            }.onSuccess { saver = receiver }
                .onFailure { AppLogger.w(TAG, "The Saver receiver could not be registered: ${it.javaClass.simpleName}; a charger or the app start releases it") }
        }

        @Synchronized
        fun disarmSaver(context: Context) {
            val receiver = saver ?: return
            runCatching { context.applicationContext.unregisterReceiver(receiver) }
            saver = null
        }

        /**
         * The audio mode back to NORMAL counts as a call end (§3.9 trigger table). The listener API exists from Android 12
         * (API 31); on Android 11 the call-end kick and the 15 min check release the hold.
         */
        @Synchronized
        fun armMode(context: Context) {
            if (mode != null || android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) return
            armModeS(context.applicationContext)
        }

        @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.S)
        private fun armModeS(app: Context) {
            val listener = AudioManager.OnModeChangedListener { m ->
                if (m == AudioManager.MODE_NORMAL) TranscriptionKick.request(app, TranscriptionKick.Reason.CALL_END)
            }
            runCatching { app.getSystemService(AudioManager::class.java)?.addOnModeChangedListener(executor(app), listener) }
                .onSuccess { mode = listener }
                .onFailure { AppLogger.w(TAG, "The audio mode listener could not be added: ${it.javaClass.simpleName}; the call-end kick covers it") }
        }

        @Synchronized
        fun disarmMode(context: Context) {
            val listener = mode ?: return
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S && listener is AudioManager.OnModeChangedListener) {
                runCatching { context.applicationContext.getSystemService(AudioManager::class.java)?.removeOnModeChangedListener(listener) }
            }
            mode = null
        }

        @androidx.annotation.VisibleForTesting
        fun resetForTest(context: Context) {
            disarmThermal(context)
            disarmSaver(context)
            disarmMode(context)
            sweepOnCharger = false
        }
    }
}

/** The fixed 15 min fallback for CALL and HOT holds (§4.2). Never retries: it queues itself again while a hold remains. */
class TranscriptionHeldCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        com.baba.callvault.utils.runCatchingSuspend { TranscriptionHolds.check(applicationContext) }
            .onFailure {
                AppLogger.w("CV:TranscriptionHolds", "The held-run check failed: ${it.javaClass.simpleName}")
                // Checked again in 15 min, never given up (Q35).
                TranscriptionHolds.scheduleHeldCheck(applicationContext, ExistingWorkPolicy.APPEND_OR_REPLACE)
            }
        return Result.success()
    }
}
