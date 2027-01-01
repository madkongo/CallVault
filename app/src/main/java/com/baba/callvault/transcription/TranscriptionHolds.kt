/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.BroadcastReceiver
import com.baba.callvault.utils.PromotedWork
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
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import com.baba.callvault.utils.safelog.templates.MiscLines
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
                val held = parked.copy(holdReason = holdReasonOf(reason), storageKey = null, heldAtMs = nowMs(), toldAtMs = null)
                rehold(app, held)
                // The few-ms window (r2 M1): the call may have ended, and its kick run, before this record was written.
                if (reason == YieldReason.CALL && yieldsNow(app, kindOf(held)) != YieldReason.CALL) {
                    TranscriptionKick.request(app, TranscriptionKick.Reason.CALL_END)
                }
            }
        }.onFailure {
            AppLogger.w(TAG, "A held run could not be recorded in full: ${it.javaClass.simpleName}")
            // The record may be written with its release not armed (r1 L3): the app start re-arms what a record holds.
            CallEndLog.record(app, SafeLine.of(LibraryLines.TRANSCRIPTION_HOLD_NOT_FULLY_RECORDED, Arg.failure(it)))
        }
    }

    /** Writes a held record as it is (a hold, or a rename of one) and arms its release. */
    fun rehold(context: Context, held: Parked) {
        val app = context.applicationContext
        // A call held again is a new hold: its run is queued as a new one the next time.
        clearPending -= held.key
        // A record the disk refused is no hold: thrown, so the caller keeps its run (holdForMissingModel returns false, hold() logs).
        check(TranscriptionParking.park(app, held)) { "the hold record was not committed" }
        when (held.holdReason) {
            // Queued at once, needing a charger: a charger starts it with no wake before (§4.2).
            HoldReason.SAVER -> {
                TranscriptionScheduler.enqueueParked(app, held, forceCharging = true)
                Listeners.armSaver(app, sweep = false)
            }
            HoldReason.CALL -> {
                scheduleHeldCheck(app, policyForHold(app))
                Listeners.armMode(app)
            }
            HoldReason.HOT -> {
                scheduleHeldCheck(app, policyForHold(app))
                Listeners.armThermal(app)
            }
            // Woken by an event only (the model arriving, the engine being set up, the app start): no work exists, no timer runs.
            HoldReason.MOBILE_DATA, HoldReason.MODEL -> Unit
        }
    }

    /**
     * Holds the run [parked] describes because nothing can transcribe: no speech model on the phone and no usable cloud engine
     * (BabApps #576). Never retried: a retry ran again within seconds, once per waiting call, and each run started WorkManager's
     * foreground service for nothing. Says why once per hold in the always-on log, and tells the user once (tap: the model's
     * place). Off the main thread (prefs commit). Never throws. NO limit on how many calls are held: the notice promises that they
     * are transcribed once there is a model, so none is ever dropped (a record is small, one commit per call end).
     *
     * Returns whether the hold was RECORDED; false means the run is not held and the caller must keep it (retry or queue it), never
     * forget it. After the record is written the engine is asked once more, so a model that arrived between the caller's decision and
     * this write (its release found nothing to release) releases the run now instead of stranding it.
     */
    fun holdForMissingModel(context: Context, parked: Parked, kind: TranscriptionRunGate.Kind): Boolean {
        val app = context.applicationContext
        val recorded = runCatching {
            recordHold(app, parked.copy(holdReason = HoldReason.MODEL, storageKey = null, heldAtMs = nowMs(), toldAtMs = null))
            CallEndLog.record(app, SafeLine.of(LibraryLines.TRANSCRIPTION_HELD_NO_MODEL, Arg.code(kind)))
        }.onFailure {
            AppLogger.w(TAG, "A run held for the model could not be recorded: ${it.javaClass.simpleName}")
            CallEndLog.record(app, SafeLine.of(LibraryLines.TRANSCRIPTION_HOLD_NOT_FULLY_RECORDED, Arg.failure(it)))
        }.isSuccess
        if (!recorded) return false
        runCatching { ModelWaitingNotice.tellOnce(app) }
            .onFailure {
                AppLogger.w(TAG, "The model notice could not be told: ${it.javaClass.simpleName}")
                CallEndLog.record(app, SafeLine.of(LibraryLines.TRANSCRIPTION_MODEL_NOTICE_SKIPPED))
            }
        if (runCatching { engineReadyNow(app, parked) }.getOrDefault(false)) TranscriptionKick.request(app, TranscriptionKick.Reason.MODEL_READY)
        return true
    }

    /** Test seam: writes a model hold's record (a failed write must keep the run, see [holdForMissingModel]). */
    @androidx.annotation.VisibleForTesting
    internal var recordHold: (Context, Parked) -> Unit = ::rehold

    /**
     * Test seam: whether a run of [record] could START now, strictly: an installed model, or its cloud engine with endpoint, consent
     * and key ([TranscriptionEngineChoice.isReady]). Every release of a model hold goes through it, so an event that did not make
     * anything ready (a cloud service chosen before its key is typed) releases nothing.
     */
    @androidx.annotation.VisibleForTesting
    internal var engineReadyNow: (Context, Parked) -> Boolean = { context, record ->
        val prefs = com.baba.callvault.data.AppPreferences(context)
        val model = com.baba.callvault.transcription.model.TranscriptionModelChoice.forRun(context, prefs, record.language)
        val service = record.service?.let { com.baba.callvault.transcription.cloud.TranscriptionService.fromKey(it) }
        TranscriptionEngineChoice.isReady(context, prefs, model, service)
    }

    /** Test seam: the display names of the recordings that exist; null when the catalog cannot be read (nothing is then dropped). */
    @androidx.annotation.VisibleForTesting
    internal var existingRecordings: suspend (Context) -> Set<String>? = { context ->
        com.baba.callvault.data.recordings.RecordingCatalog.allOrNull(context)?.map { it.displayName }?.toSet()
    }

    /** A held call younger than this is never dropped as "deleted": its catalog row may not be written yet. */
    const val PRUNE_MIN_AGE_MS = 10 * 60 * 1000L

    /**
     * Drops the model holds whose recording was deleted meanwhile (BabApps #576): they have nothing left to transcribe, and a
     * release would queue a run for a call that is gone. Suspending (the catalog read), so the kick calls it before a release; never
     * from the synchronised [release]. An unreadable catalog drops nothing (unknown is not "gone"), and a hold younger than
     * [PRUNE_MIN_AGE_MS] stays. Returns how many were dropped.
     */
    suspend fun pruneDeletedModelHolds(context: Context): Int {
        val app = context.applicationContext
        val candidates = com.baba.callvault.utils.runCatchingSuspend { TranscriptionParking.all(app) }.getOrNull()
            ?.filter { it.holdReason == HoldReason.MODEL && it.displayName != null && (it.heldAtMs ?: Long.MAX_VALUE) <= nowMs() - PRUNE_MIN_AGE_MS }
            .orEmpty()
        if (candidates.isEmpty()) return 0
        val names = existingRecordings(app) ?: return 0
        val gone = candidates.filter { it.displayName !in names }
        var dropped = 0
        for (record in gone) if (com.baba.callvault.utils.runCatchingSuspend { TranscriptionParking.clear(app, record.key) }.getOrDefault(false)) dropped++
        if (dropped > 0) CallEndLog.record(app, SafeLine.of(LibraryLines.TRANSCRIPTION_HELD_RUNS_DROPPED_DELETED, Arg.count(dropped)))
        return dropped
    }

    /** Test seam: the held check's enqueue (its policy is the only thing a test needs to tell apart). */
    @androidx.annotation.VisibleForTesting
    internal var heldCheckEnqueue: (Context, ExistingWorkPolicy) -> Unit = { context, policy ->
        val request = OneTimeWorkRequestBuilder<TranscriptionHeldCheckWorker>()
            .setInitialDelay(HELD_CHECK_DELAY_MINUTES, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(HELD_CHECK_WORK_NAME, policy, request)
    }

    /** Test seam: whether the held check is RUNNING now; null when WorkManager does not answer. */
    @androidx.annotation.VisibleForTesting
    internal var heldCheckRunning: (Context) -> Boolean? = { context ->
        TranscriptionWorkList.byUniqueName(context, HELD_CHECK_WORK_NAME)?.any { it.state == androidx.work.WorkInfo.State.RUNNING }
    }

    /**
     * KEEP for a hold, so a check already waiting stays; but a check RUNNING now may already have read the store without this
     * hold and end with no check queued (r1 L4, Kotlin LOW), so then (or unread) the new one is appended after it.
     */
    private fun policyForHold(context: Context): ExistingWorkPolicy =
        if (heldCheckRunning(context) != false) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP

    /** Test seam: the wall clock (a hold's age, for the stale-signal re-check). */
    @androidx.annotation.VisibleForTesting
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /** KEEP from a hold (a check already waiting stays); APPEND_OR_REPLACE from the check itself, which is still RUNNING. */
    fun scheduleHeldCheck(context: Context, policy: ExistingWorkPolicy) {
        runCatching { heldCheckEnqueue(context.applicationContext, policy) }
            .onFailure { AppLogger.w(TAG, "The held-run check could not be queued: ${it.javaClass.simpleName}") }
    }

    /** What ended a hold. */
    enum class Trigger {
        CALL_END, COOLED, SAVER_OFF, APP_START, HELD_CHECK,

        /** A speech model arrived (a finished download or import), or the engine was set up (BabApps #576). */
        MODEL_READY,
    }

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
     * name) and its record removed. Returns how many. Off the main thread; never throws. Serialised (r1 L5): the kick job and
     * the held check never both queue one record, which would REPLACE a run that had just started.
     */
    @Synchronized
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
        var modelReleased = 0
        // One readiness answer per service for this whole release: the key check is a Keystore decrypt, and this runs under the lock (BabApps #576 L1).
        // On this phone the run's own language can pick another model file, so there it is one answer per language.
        val readyBy = HashMap<Pair<String?, String?>, Boolean>()
        // A check that throws counts as not ready for the rest of this release (told once here), so it is not repeated for every held call.
        val ready: (Parked) -> Boolean = { record ->
            readyBy.getOrPut(record.service to TranscriptionRouting.languageForModel(app, record.service, record.language)) {
                runCatching { engineReadyNow(app, record) }.onFailure {
                    AppLogger.w(TAG, "The engine readiness check failed: ${it.javaClass.simpleName}")
                    CallEndLog.record(app, SafeLine.of(MiscLines.TRANSCRIPTION_HELD_CHECK_FAILED, Arg.failure(it)))
                }.getOrDefault(false)
            }
        }
        for (record in held) {
            // One record's check can fail (a refused re-hold, a readiness check that throws): that record stays as it is, told, and the loop
            // goes on, so the others are released, the notice and the listeners are looked after and the 15 minute chain is kept.
            val due = runCatching { isDue(app, record, trigger, saverOver, ready) }.onFailure {
                AppLogger.w(TAG, "A held run could not be checked: ${it.javaClass.simpleName}")
                CallEndLog.record(app, SafeLine.of(MiscLines.TRANSCRIPTION_HELD_CHECK_FAILED, Arg.failure(it)))
            }.getOrDefault(false)
            if (!due) continue
            if (runCatching { releaseOne(app, record) }.onFailure {
                    AppLogger.w(TAG, "A held run could not be queued again: ${it.javaClass.simpleName}")
                }.isSuccess) {
                released++
                if (record.holdReason == HoldReason.MODEL) modelReleased++
            }
        }
        if (released > 0) CallEndLog.record(app, SafeLine.of(LibraryLines.TRANSCRIPTION_HELD_RUNS_RELEASED, Arg.count(released), Arg.code(trigger)))
        // The notice is taken down only when something became ready (a run was released, or the chosen engine is ready now), so a
        // release that found nothing ready does not clear it, and it is not posted again afterwards (BabApps #576). A later loss is told again.
        val engineReady = trigger == Trigger.MODEL_READY && ready(Parked(null, null, false, null, false))
        if (modelReleased > 0 || engineReady) {
            ModelWaitingNotice.clear(app)
        } else if (trigger == Trigger.APP_START && held.any { it.holdReason == HoldReason.MODEL }) {
            // A notice that could not be shown (notifications off) is tried again at the start; one already shown is not repeated.
            runCatching { ModelWaitingNotice.tellOnce(app) }
                .onFailure { CallEndLog.record(app, SafeLine.of(LibraryLines.TRANSCRIPTION_MODEL_NOTICE_SKIPPED)) }
        }
        rearm(app)
        return released
    }

    /** Whether [record] is released by [trigger]. May throw (a refused re-hold, a readiness check): [release] answers for each record on its own. */
    private fun isDue(app: Context, record: Parked, trigger: Trigger, saverOver: Boolean, ready: (Parked) -> Boolean): Boolean = when (trigger) {
        Trigger.CALL_END -> record.holdReason == HoldReason.CALL || (record.holdReason == HoldReason.SAVER && saverOver)
        // The listener reports the status it is registered with: only a phone no longer hot releases (r1 L1, E5).
        Trigger.COOLED -> record.holdReason == HoldReason.HOT && yieldsNow(app, kindOf(record)) != YieldReason.HOT
        Trigger.SAVER_OFF -> record.holdReason == HoldReason.SAVER && saverOver
        // The model hold has one release besides the event: the app start, which finds a model that arrived while the app was dead.
        Trigger.MODEL_READY -> record.holdReason == HoldReason.MODEL && ready(record)
        Trigger.APP_START, Trigger.HELD_CHECK -> when (record.holdReason) {
            HoldReason.SAVER -> saverOver
            HoldReason.MODEL -> trigger == Trigger.APP_START && ready(record)
            else -> recheck(app, record, trigger)
        }
    }

    /**
     * The fallback and app-start re-check of a CALL or HOT hold: true when it is due. A run that would yield for another
     * reason now is held under that one (r1 L2: a call hold that is now a Saver hold costs no 15 min checks). A CALL hold older
     * than an hour is verified by [StaleCallSignal] (r1 M3): a signal with no call on the phone releases it.
     */
    private fun recheck(context: Context, record: Parked, trigger: Trigger): Boolean {
        val now = yieldsNow(context, kindOf(record)) ?: return true
        val reason = holdReasonOf(now)
        if (reason != record.holdReason) {
            rehold(context, record.copy(holdReason = reason, heldAtMs = nowMs(), toldAtMs = null))
            return false
        }
        if (reason != HoldReason.CALL || trigger != Trigger.HELD_CHECK) return false
        return StaleCallSignal.verify(context, record, nowMs())
    }

    /**
     * Keys whose run [releaseOne] queued but whose record could not be removed (this process): the record stays, so the next release finds it
     * again, and it must not queue the run a second time with REPLACE, which restarts a run that may be RUNNING by now. They are queued
     * with KEEP: the run already there stays. Left when the clear works, or when the call is held again ([rehold]).
     */
    private val clearPending: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Queued first, then forgotten: a process death in between leaves the record, which the next release queues again. */
    private fun releaseOne(context: Context, record: Parked) {
        val key = record.key
        val policy = if (key in clearPending) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE
        TranscriptionScheduler.enqueueParked(context, record.copy(holdReason = HoldReason.MOBILE_DATA), policy = policy)
        clearPending += key
        // A record that could not be removed is not "released": it stays, and the next release queues it again (the same unique name,
        // so one run, never two: KEEP leaves the first alone).
        check(TranscriptionParking.clear(context, key)) { "the released hold record was not removed" }
        clearPending -= key
    }

    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() {
        clearPending.clear()
    }

    /** The sweep's charger retry is swapped for a plain one once Saver is off (§4.2). */
    private fun swapChargerSweep(context: Context) {
        PromotedWork.cancelUniqueWork(WorkManager.getInstance(context), SWEEP_RETRY_CHARGER_WORK_NAME)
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
        // A Saver hold whose charger request is missing (a death between the record and the request, or a failed enqueue,
        // r1 L3) would have no trigger left: its request is queued again. Unread work list: left as it is.
        runCatching { TranscriptionParking.all(context) }.getOrNull().orEmpty().filter { it.holdReason == HoldReason.SAVER }.forEach { saver ->
            val work = TranscriptionWorkList.byUniqueName(context, TranscriptionScheduler.PARKED_WORK_PREFIX + saver.key) ?: return@forEach
            if (work.none { !it.state.isFinished }) TranscriptionScheduler.enqueueParked(context, saver, forceCharging = true)
        }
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
        /** A ModeChangeSubscription (API 31), kept as Any so this object loads on API 30. */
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
            // The listener is made inside the API-31 class the call path already uses (ModeChangeSubscription).
            runCatching {
                com.baba.callvault.services.recording.ModeChangeSubscription(requireNotNull(app.getSystemService(AudioManager::class.java)), executor(app)) { m ->
                    if (m == AudioManager.MODE_NORMAL) TranscriptionKick.request(app, TranscriptionKick.Reason.CALL_END)
                }
            }
                .onSuccess { mode = it }
                .onFailure { AppLogger.w(TAG, "The audio mode listener could not be added: ${it.javaClass.simpleName}; the call-end kick covers it") }
        }

        @Synchronized
        fun disarmMode(context: Context) {
            val listener = mode ?: return
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                runCatching { (listener as? com.baba.callvault.services.recording.ModeChangeSubscription)?.cancel() }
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
