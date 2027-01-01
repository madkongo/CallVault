/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import com.baba.callvault.utils.isDeferredPromotion
import com.baba.callvault.data.settings.FreezeGate
import com.baba.callvault.data.settings.FrozenConsumer
import com.baba.callvault.data.LibraryWords
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.system.net.HttpOneRun
import android.content.Context
import android.os.SystemClock
import androidx.core.net.toUri
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.transcription.cloud.TranscriptionService
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.transcription.model.TranscriptionModelChoice
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import com.baba.callvault.utils.safelog.templates.MiscLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.baba.callvault.utils.workerStopReason
import android.annotation.SuppressLint

/**
 * Runs transcription in the background, either over the whole backlog or for one recording the user
 * tapped.
 *
 * Deliberately thin: everything worth testing lives in [TranscriptionRunner], which does not need
 * WorkManager or the native library to exercise.
 */
class TranscriptionWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    /**
     * Asked for by WorkManager when this runs as expedited work, and used by [doWork] otherwise.
     * See [HeavyWorkNotification] for why a job this heavy must not run at cached-process priority.
     */
    override suspend fun getForegroundInfo(): ForegroundInfo =
        HeavyWorkNotification.forWork(applicationContext, R.string.heavy_work_transcribing)

    /**
     * Writes the run's start and end to the always-on Drive journal, so one report shows what the phone was
     * transcribing around every Drive sweep (a Honor phone's sweeps stalled while 6 whisper threads ran).
     */
    /** The one owner of this run's foreground start (BabApps #576): see [com.baba.callvault.utils.ForegroundPromotion]. */
    private val promotion = com.baba.callvault.utils.ForegroundPromotion(this)

    override suspend fun doWork(): Result = promotion.settling { runWork() }

    private suspend fun runWork(): Result {
        // G09-A F2: before the run gate and the engine choice. success(), not parked, not retried: the lift queues it again.
        if (FreezeGate.holds(applicationContext, FrozenConsumer.TRANSCRIPTION_RUN)) return Result.success()
        val started = SystemClock.elapsedRealtime()
        fun journal(line: SafeLine) = com.baba.callvault.system.storage.DriveCopyJournal.record(applicationContext, line)
        val attempt = runAttemptCount + 1
        val userRequested = inputData.getBoolean(KEY_USER_REQUESTED, false)
        val hasRecording = inputData.getString(KEY_DISPLAY_NAME) != null
        journal(SafeLine.of(LibraryLines.TRANSCRIPTION_RUN_START, Arg.count(attempt), Arg.flag(userRequested), Arg.flag(hasRecording)))
        // A run that was parked for mobile data (audit #16) or held (G10-C) is no longer waiting once it starts.
        TranscriptionParking.clearRun(applicationContext, parkedRun())
        // An after-call run is its own unique work (review C124), so two runs can now be scheduled at once;
        // the gate keeps an unattended one from decoding on top of another. Refused means try again soon.
        val kind = runKind()
        // "After each call" limited to one SIM (issue #81). In the worker, because finding this call's SIM waits for
        // its call-log row and the call-end code that queued the run must not wait; and before the run gate, so that
        // wait never holds the gate, blocks a tap, or leaves a skipped call looking like a running transcription.
        val afterCallName = inputData.getString(KEY_DISPLAY_NAME)?.takeIf { inputData.getBoolean(KEY_AFTER_CALL, false) }
        // The mode decides at run time too (G10 §3.5, N2-116): switched away from "after each call" since it was queued.
        val mode = AppPreferences(applicationContext).getTranscriptionMode()
        if (afterCallName != null && !mode.transcribesOnCallEnd) {
            val droppedTemplate = when (mode) {
                TranscriptionMode.MANUAL -> LibraryLines.AFTER_CALL_DROPPED_MANUAL
                TranscriptionMode.AFTER_EACH_CALL -> LibraryLines.AFTER_CALL_DROPPED_AFTER_EACH_CALL
                TranscriptionMode.AUTOMATIC -> LibraryLines.AFTER_CALL_DROPPED_AUTOMATIC
            }
            val dropped: SafeLine = SafeLine.of(droppedTemplate)
            com.baba.callvault.system.diagnostics.CallEndLog.record(applicationContext, dropped)
            return Result.success()
        }
        if (afterCallName != null && withContext(Dispatchers.IO) { afterCallSimSkip(applicationContext, afterCallName, id) }) {
            journal(SafeLine.of(LibraryLines.TRANSCRIPTION_RUN_SKIPPED_SIM))
            return Result.success()
        }
        // A call, a hot phone, Battery Saver (G10 §4.1): read before the gate and before setForeground, and HELD, not retried
        // on back-off (§4.2): an event releases it. A tap yields only to a call.
        val yieldWatch = RunYield.Watch(kind.asRunKind())
        yieldWatch.reason(applicationContext)?.let { reason ->
            journal(SafeLine.of(LibraryLines.TRANSCRIPTION_RUN_HELD, Arg.code(reason), Arg.code(kind)))
            TranscriptionHolds.hold(applicationContext, parkedRun(), reason, isPeriodic)
            return Result.success()
        }
        // A lasting precondition (no model, no cloud set-up, a metered network the switch forbids) ends the run BEFORE the gate: a
        // run that holds the gate only to find it cannot start used to refuse every other run behind it as BUSY and then wake
        // them all by leaving (BabApps #576, A-1).
        val early = AppPreferences(applicationContext)
        val earlyModel = TranscriptionModelChoice.forRun(applicationContext, early, inputData.getString(KEY_LANGUAGE))
        lastingPreconditionExit(early, earlyModel, chooseEngine(early, earlyModel))?.let { return it }
        // Summaries already wait for a transcription; this is the other half. Both models in the main process
        // are ~2.5 GB and 12 threads, slower and hotter, and the same pairing can crash (review R38, C83).
        // A cloud run uses no model on this phone, so a summary holding the permit does not hold it back (G10 §2.3).
        if (isSummaryRunning() && !choosesCloud()) {
            journal(SafeLine.of(LibraryLines.TRANSCRIPTION_RUN_DEFERRED_SUMMARY))
            return retryLater("a summary is running", LibraryWords.word(LibraryLines.RETRY_REASON_SUMMARY), TranscriptionDeferrals.Cause.SUMMARY)
        }
        if (!TranscriptionRunGate.tryEnter(kind, id)) {
            journal(SafeLine.of(LibraryLines.TRANSCRIPTION_RUN_DEFERRED_BUSY, Arg.code(kind)))
            return retryLater("another transcription is running", LibraryWords.word(LibraryLines.RETRY_REASON_BUSY), TranscriptionDeferrals.Cause.BUSY)
        }
        return try {
            val result = runBatch(yieldWatch)
            // WorkManager has no public test for "is a retry"; the class check is what the original code did, and the source-scan
            // test (TranscriptionWorkerPeriodicTest) wants no bare Result.retry() call here, so equals() is not an option.
            @SuppressLint("RestrictedApi")
            val retrying = result is Result.Retry
            if (!retrying) TranscriptionDeferrals.clear(applicationContext, id)
            journal(SafeLine.of(LibraryLines.TRANSCRIPTION_RUN_END, Arg.cls(result::class), Arg.seconds((SystemClock.elapsedRealtime() - started) / 1000)))
            result
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            journal(SafeLine.of(LibraryLines.TRANSCRIPTION_RUN_CANCELLED, Arg.seconds((SystemClock.elapsedRealtime() - started) / 1000), Arg.status(workerStopReason())))
            throw e
        } catch (t: Throwable) {
            journal(SafeLine.of(LibraryLines.TRANSCRIPTION_RUN_CRASHED, Arg.seconds((SystemClock.elapsedRealtime() - started) / 1000), Arg.cls(t)))
            throw t
        } finally {
            TranscriptionRunGate.leave(kind, id)
        }
    }

    private fun TranscriptionRunGate.Kind.asRunKind(): RunKind = when (this) {
        TranscriptionRunGate.Kind.TAP -> RunKind.TAP
        TranscriptionRunGate.Kind.AFTER_CALL -> RunKind.AFTER_CALL
        TranscriptionRunGate.Kind.SWEEP -> RunKind.SWEEP
    }

    /** What this run is, for [TranscriptionRunGate]: a tap, an unattended after-call run, or a queue drain. */
    private fun runKind(): TranscriptionRunGate.Kind = when {
        inputData.getBoolean(KEY_USER_REQUESTED, false) -> TranscriptionRunGate.Kind.TAP
        inputData.getString(KEY_DISPLAY_NAME) != null -> TranscriptionRunGate.Kind.AFTER_CALL
        else -> TranscriptionRunGate.Kind.SWEEP
    }

    /** The engine this run would use now: its own override ("transcribe again", #72), else the setting. */
    private fun chooseEngine(prefs: AppPreferences, model: TranscriptionModel): TranscriptionEngineChoice {
        val single = inputData.getString(KEY_DISPLAY_NAME)
        val serviceOverride = inputData.getString(KEY_SERVICE)?.let { TranscriptionService.fromKey(it) }
        return TranscriptionEngineChoice.choose(
            applicationContext, prefs, model, isNamedRun = single != null, serviceOverride = serviceOverride, oneRunName = single,
        )
    }

    /**
     * The exits for a LASTING precondition (BabApps #576, A-1/A-2): no speech model, a cloud service not set up, a metered network
     * the switch does not allow. Such a run never takes the gate, never goes foreground and never retries on WorkManager's back-off
     * (a retry only finds the same thing, once per attempt): it is held until the precondition's own ready signal, or ends. Null
     * when the run may go on.
     */
    private suspend fun lastingPreconditionExit(prefs: AppPreferences, model: TranscriptionModel, chosen: TranscriptionEngineChoice): Result? {
        when (chosen) {
            is TranscriptionEngineChoice.Run -> Unit
            // Held, never retried: the hold is released by the MODEL_READY kick (a finished download or import), by the engine
            // being set up, and by the app start when the model is found there. The nightly sweep keeps its one-time retry.
            TranscriptionEngineChoice.WaitForModel -> {
                AppLogger.i(TAG, "Model ${model.id} is not installed yet; holding the run")
                if (isPeriodic) {
                    return retryLater("model ${model.id} not installed", SweepRetryLines.modelMissing(model), TranscriptionDeferrals.Cause.MODEL_MISSING)
                }
                if (TranscriptionHolds.holdForMissingModel(applicationContext, parkedRun(), runKind())) return Result.success()
                // The hold could not be written: the run is kept, never forgotten. Its back-off is exponential and it starts no
                // foreground service, so a store that stays unwritable costs one quiet attempt per back-off step.
                return retryLater("model ${model.id} not installed and the hold could not be recorded", SweepRetryLines.modelMissing(model), TranscriptionDeferrals.Cause.MODEL_MISSING)
            }
            // A sweep with no key set up would mark every waiting call failed; it waits instead.
            TranscriptionEngineChoice.CloudNotSetUp -> {
                AppLogger.i(TAG, "Cloud transcription is chosen but not set up; nothing transcribed")
                return Result.success()
            }
        }
        // The switch can be turned off after this run was queued with "any network" (review R23): look again now.
        if (UnattendedRunPolicy.mustWaitForUnmetered(chosen.isCloud, prefs.getTranscriptionCloudMobileData(), isNetworkMetered())) {
            AppLogger.i(TAG, "Cloud run not started: mobile data is not allowed and the network is metered")
            com.baba.callvault.system.storage.DriveCopyJournal.record(applicationContext, SafeLine.of(LibraryLines.TRANSCRIPTION_RUN_DEFERRED_METERED))
            // Parked, not retried: a retry waits out WorkManager's back-off, up to 5 h, even once the switch is on again
            // (audit #16). The nightly sweep keeps its own one-time retry.
            if (isPeriodic) return retryLater("mobile data is not allowed for cloud transcription", LibraryWords.word(LibraryLines.RETRY_REASON_MOBILE_DATA), null)
            TranscriptionScheduler.parkForMobileData(applicationContext, parkedRun())
            return Result.success()
        }
        return null
    }

    private suspend fun runBatch(yieldWatch: RunYield.Watch): Result = withContext(Dispatchers.IO) {
        // Promote out of cached-process priority before allocating anything. Best-effort: a phone that
        // refuses the foreground service should still transcribe, just more vulnerable to being killed
        // — failing the whole job here would be a worse outcome than the risk it guards against.
        // True when the start was DEFERRED (no start could be queued safely yet: ForegroundPromotion says why): nothing was started, nothing was loaded,
        // and the run ends with a retry (below), so a start is never queued behind that service's stop (BabApps #576).
        suspend fun promote(): Boolean = promotion.promote(getForegroundInfo())
            .onFailure { AppLogger.w(TAG, "Could not run transcription in the foreground: ${it.javaClass.simpleName}") }
            .isDeferredPromotion()

        fun foregroundDeferred(): Result =
            retryLater("the foreground start was deferred", Arg.line(SafeLine.of(MiscLines.RETRY_REASON_FOREGROUND)), TranscriptionDeferrals.Cause.SYSTEM_STOP)

        // An automatic run is promoted below, once every quick early exit has passed (BabApps #576: a run promoted and then
        // ended at once makes WorkManager start and stop its foreground service, and a stop queued before the next run's start kills
        // the app: see ForegroundPromotion). A run the user just confirmed is decided later still, once its length is known:
        // see [TranscriptionNoticePolicy].
        val userRequested = inputData.getBoolean(KEY_USER_REQUESTED, false)

        val prefs = AppPreferences(applicationContext)

        val model = TranscriptionModelChoice.forRun(applicationContext, prefs, inputData.getString(KEY_LANGUAGE))
        val single = inputData.getString(KEY_DISPLAY_NAME)
        val serviceOverride = inputData.getString(KEY_SERVICE)?.let { TranscriptionService.fromKey(it) }

        // The lasting preconditions were checked before the gate (see [runWork]); looked at again here for the one that changed in
        // between (a model deleted, a switch turned). The same exits, so the run still ends without a retry.
        val chosen = chooseEngine(prefs, model)
        lastingPreconditionExit(prefs, model, chosen)?.let { return@withContext it }
        val engine = chosen as TranscriptionEngineChoice.Run
        val names = if (single != null) {
            listOf(single)
        } else {
            TranscriptionQueue.pending(applicationContext, prefs.getTranscriptionBatchLimit())
        }

        if (names.isEmpty()) {
            AppLogger.i(TAG, "Nothing to transcribe")
            return@withContext Result.success()
        }

        // Every early exit is behind us (a mode, a hold, the gate, the engine, the network, an empty list): only now is the run
        // worth a foreground service (ForegroundAfterEarlyExitsGuardTest).
        if (!userRequested && promote()) return@withContext foregroundDeferred()

        AppLogger.i(TAG, "Transcribing ${names.size} recording(s) with ${engine.modelId}")

        if (userRequested) {
            // A user request always names one recording. Its length is read from the container, which
            // costs milliseconds and happens before the model is loaded.
            val estimatedMs = single?.let { estimatedMsFor(it, prefs, serviceOverride, model) } ?: 0L
            if (TranscriptionNoticePolicy.showsNotification(userRequested = true, estimatedMs = estimatedMs)) {
                AppLogger.i(TAG, "Showing the notification: this run may outlast Android's job limit (~${estimatedMs / 1000}s)")
                if (promote()) return@withContext foregroundDeferred()
            } else {
                AppLogger.i(TAG, "No notification: the user just confirmed this run and it is short (~${estimatedMs / 1000}s)")
            }
        }

        // Watch for a stop and pass it to whisper. `onStopped` is final on CoroutineWorker, and the
        // batch only consults isStopped *between* recordings — so without this a stop mid-recording
        // would leave the phone at ~600% CPU until that recording finished on its own. Covers the
        // routes stopNow cannot: a lost constraint, or a system-imposed cancellation.
        // Progress has two halves that arrive from different places: which recording of how many
        // (from the runner, between files) and how far through this one (from whisper, continuously).
        // The UI needs both at once, so they are held here and always published together.
        var latestCompleted = 0
        var latestTotal = names.size
        var latestCurrent = ""

        // The percentage is kept here, with the run, rather than on whatever screen is watching.
        // Kept in the composition it used to be, rotating the phone threw away the clock behind it
        // and the figure fell back to 1% and climbed again — which reads as the transcription
        // starting over (issue #34). See [TranscriptionProgressTracker].
        val progress = TranscriptionProgressTracker()

        // Every setProgress is a database write that wakes every observer, and the figure is a whole percent
        // sampled every 400 ms, so most samples repeat the last (review R41). Only a different one is written.
        val publishGate = ProgressPublishGate()

        suspend fun publishProgress(percent: Int) {
            if (!publishGate.shouldPublish(latestCompleted, latestTotal, latestCurrent, percent)) return
            setProgress(
                workDataOf(
                    KEY_COMPLETED to latestCompleted,
                    KEY_TOTAL to latestTotal,
                    KEY_CURRENT to latestCurrent,
                    KEY_PERCENT to percent
                )
            )
        }

        // Set just before the normal end of the batch, so the watcher's own cancellation then is not read as a stop.
        var finishedNormally = false
        // The yield watch (G10 §4.1, §4.3): a call every 5th tick (2 s), heat and Saver at each pass boundary; a yield is set
        // on this work's tokens, which abort the native pass (or the next cloud request) through the token.
        val yieldTicker = YieldTicker(yieldWatch) { EngineRuns.snapshot().firstOrNull { it.workId == id } }
        val abortWatcher = launch {
            runAbortWatch(
                isStopped = { isStopped },
                // Republish on the same tick. The percentage lives in native memory and changes
                // continuously, so it can only reach the UI by being sampled — and this loop was
                // already running, so it costs nothing to add. Whisper reports only at chunk
                // boundaries, so the tracker fills the long gaps between its anchors.
                sample = {
                    yieldTicker.tick(applicationContext)?.let { reason -> EngineRuns.interruptWork(id, Interrupt.Yield(reason)) }
                    publishProgress(
                        progress.percent(
                            reportedPercent = engine.progressPercent(),
                            nowMs = SystemClock.elapsedRealtime(),
                        )
                    )
                },
                // This work request's own runs only (G10 §2.0): a stopped sweep never reaches a tapped run's recording, so
                // there is no longer an "owns the engine" question to ask. Android or WorkManager stopping the work is a
                // system stop, never a user's (H5); a user Stop wrote UserStop on the token first, and it wins.
                requestAbort = { EngineRuns.interruptWork(id, Interrupt.SystemStop("stopReason=${workerStopReason()}")) },
                ownsEngine = { true },
                finishedNormally = { finishedNormally },
                onAbort = { AppLogger.i(TAG, it) },
                pollMs = ABORT_POLL_MS,
            )
        }

        val runner = engine.transcriber
            ?.let { TranscriptionRunner(applicationContext, transcriber = it) }
            ?: TranscriptionRunner(applicationContext)
        // A passing cloud failure (429, 5xx, no network) is retried with back-off, a few times only.
        // The one-run http send (an OK that is not kept) is never retried: a failure ends FAILED with its own cause.
        val isOneRunSend = single != null && HttpOneRun.token.holds(single)
        val canRetryLater = engine.isCloud && !isOneRunSend && TranscriptionRouting.mayRetryCloud(
            // Deferrals (busy, hot, metered, summary) also bump runAttemptCount; only real cloud failures spend the budget.
            TranscriptionDeferrals.realAttempts(runAttemptCount, TranscriptionDeferrals.count(applicationContext, id))
        )
        val transcribed = runner.runBatch(
            modelId = engine.modelId,
            modelPath = engine.modelPath,
            language = TranscriptionLanguageChoice.resolve(
                chosen = inputData.getString(KEY_LANGUAGE),
                setting = prefs.getTranscriptionLanguage()
            ),
            displayNames = names,
            shouldStop = { isStopped },
            canRetryLater = canRetryLater,
            request = RunRequest(
                kind = when (runKind()) {
                    TranscriptionRunGate.Kind.TAP -> RunKind.TAP
                    TranscriptionRunGate.Kind.AFTER_CALL -> RunKind.AFTER_CALL
                    TranscriptionRunGate.Kind.SWEEP -> RunKind.SWEEP
                },
                workId = id,
                // A named request carries its own sequence; absent is 0 (r3 R3-2). The sweep reads it per recording.
                // The queue drain carries the sequence it was requested with when it has one (G11-A2); else it reads per recording.
                requestSeq = if (single != null) inputData.getLong(KEY_REQUEST_SEQ, 0L) else inputData.keyValueMap[KEY_REQUEST_SEQ] as? Long,
                requestSeqUnread = single != null && inputData.getBoolean(KEY_REQUEST_SEQ_UNREAD, false),
            ),
            onProgress = { completed, total, current ->
                // Remembered as well as published, because the abort watcher republishes the whole
                // set every tick and setProgress replaces rather than merges — dropping these would
                // blank the "2 of 5" the moment the first percentage arrived.
                latestCompleted = completed
                latestTotal = total
                latestCurrent = current
                // A new recording is a new clock; announcing the same one again changes nothing.
                progress.startRecording(
                    displayName = current,
                    estimatedMs = estimatedMsFor(current, prefs, serviceOverride, model),
                    nowMs = SystemClock.elapsedRealtime(),
                )
                publishProgress(progress.percent(reportedPercent = 0, nowMs = SystemClock.elapsedRealtime()))
            }
        )

        finishedNormally = true
        abortWatcher.cancel()
        // The one-run http send is over, whatever its result: nothing is left to claim.
        if (single != null) HttpOneRun.token.finish(single)

        // Anything left unfinished stays queued, so a later run resumes rather than restarts.
        when {
            runner.retryRequested -> retryLater("a passing cloud failure", LibraryWords.word(LibraryLines.RETRY_REASON_CLOUD_FAILURE), cause = null)
            // Held, not retried (G10 §2.5 Yield row, §4.2): its release is an event, never WorkManager's back-off.
            runner.yieldReason != null -> {
                TranscriptionHolds.hold(applicationContext, parkedRun(), requireNotNull(runner.yieldReason), isPeriodic)
                Result.success()
            }
            // Resumable, and it billed nothing: recorded as a deferral so it stays kickable (G10 §2.5, r3 L3).
            runner.systemStopped -> retryLater("the run was stopped by the system", LibraryWords.word(LibraryLines.RETRY_REASON_SYSTEM_STOP), runner.deferCause)
            // A stopped run's result is ignored by WorkManager, which reschedules a stopped periodic run itself.
            isStopped && transcribed < names.size -> if (isPeriodic) Result.success() else Result.retry()
            else -> Result.success()
        }
    }

    /** True for the nightly sweep (tagged by [TranscriptionScheduler.apply]), false for every one-time run. */
    /** This run's inputs, as [TranscriptionParking] keeps them to build the same request again. */
    private fun parkedRun() = TranscriptionParking.Parked(
        displayName = inputData.getString(KEY_DISPLAY_NAME),
        language = inputData.getString(KEY_LANGUAGE),
        userRequested = inputData.getBoolean(KEY_USER_REQUESTED, false),
        service = inputData.getString(KEY_SERVICE),
        afterCall = inputData.getBoolean(KEY_AFTER_CALL, false),
        requestSeq = inputData.keyValueMap[KEY_REQUEST_SEQ] as? Long,
        requestSeqUnread = inputData.getBoolean(KEY_REQUEST_SEQ_UNREAD, false),
        // The Drive rule rides the request's tag (G10 §7.5): a held tap must come back with it.
        driveOnly = TranscriptionTags.parse(tags).driveOnly,
    )

    private val isPeriodic: Boolean get() = tags.contains(TranscriptionScheduler.TAG_PERIODIC)

    /** Whether this run will use a cloud service (its own override, else the setting): it then never takes the permit. */
    private fun choosesCloud(): Boolean =
        (inputData.getString(KEY_SERVICE)?.let { TranscriptionService.fromKey(it) }
            ?: AppPreferences(applicationContext).getTranscriptionService()).isCloud

    /**
     * Retry, the way this run may. One-time work returns retry (WorkManager's backoff is what we want there).
     * Periodic work never does: it would run on the backoff rather than its schedule, up to 5 h late (review
     * N36), so it succeeds and queues a separate one-time retry instead. The only `Result.retry()` in this
     * class outside the stopped case; a source-scan test holds it to that.
     */
    /** [cause] null is a real failure (429, 5xx, network): it spends the cloud budget and is never kicked (r2 N1, H1). */
    private fun retryLater(reason: String, word: Arg, cause: TranscriptionDeferrals.Cause?): Result {
        if (!isPeriodic) return Result.retry().also { if (cause != null) TranscriptionDeferrals.record(applicationContext, id, cause) }
        AppLogger.i(TAG, "Nightly run cannot finish now ($reason); queueing a one-time retry")
        com.baba.callvault.system.storage.DriveCopyJournal.record(applicationContext, SafeLine.of(LibraryLines.TRANSCRIPTION_SWEEP_RETRY_QUEUED, word))
        TranscriptionScheduler.enqueueSweepRetry(applicationContext)
        return Result.success()
    }

    /**
     * How long [displayName] is expected to take on this phone, or 0 when that cannot be known.
     *
     * Read from the container rather than from the catalog's duration column: that column comes from
     * matching the call log, and plenty of recordings never match — for those an estimate built on it
     * would be zero, prediction would be off, and the figure would sit on whisper's anchors, which is
     * the stuck-looking percentage the prediction exists to cure. The container knows its own length
     * regardless, and it is the same source the confirmation dialog quotes, so the two agree.
     */
    private suspend fun estimatedMsFor(
        displayName: String,
        prefs: AppPreferences,
        // The engine this run actually uses (#72 can pick one): pricing a phone run at cloud speed skipped
        // the notification that keeps a 13-minute job alive (measured on the OP9, 2026-11-05).
        service: TranscriptionService?,
        model: TranscriptionModel,
    ): Long {
        val uri = RecordingCatalog.all(applicationContext)
            .firstOrNull { it.displayName == displayName }
            ?.localUri
            ?.toUri()
            ?: return 0L
        val audioMs = runCatching { AudioDecoder.durationMs(applicationContext, uri) }.getOrDefault(0L)
        return if (audioMs <= 0L) 0L else TranscriptionEstimate.estimateMs(
            audioMs, TranscriptionRouting.runCost(prefs, service ?: prefs.getTranscriptionService(), model),
        )
    }

    private fun isNetworkMetered(): Boolean =
        isNetworkMeteredOverride?.invoke() ?: runCatching {
            (applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager)
                .isActiveNetworkMetered
        }.getOrDefault(false) // unreadable: do not hold the run back on a guess

    companion object {
        private const val TAG = "CV:TranscriptionWorker"

        /** A test's stand-in for "is the active network metered"; null reads the real one. */
        internal var isNetworkMeteredOverride: (() -> Boolean)? = null

        /** The one-SIM rule for after-call runs (issue #81); a seam for tests. */
        @androidx.annotation.VisibleForTesting
        internal var afterCallSimSkip: suspend (Context, String, java.util.UUID) -> Boolean = AfterCallSimGate::skipTranscription

        /** Whether a summary is running; a seam so a test can say yes (the engine's flag is private-set). */
        internal var isSummaryRunning: () -> Boolean = { com.baba.callvault.summary.SummaryEngine.isRunning }

        /** How often the abort watcher checks for a stop. Cheap, and a stop should feel instant. */
        private const val ABORT_POLL_MS = 400L

        /** Input key naming a single recording, for the manual button. Absent means "drain the queue". */
        const val KEY_USER_REQUESTED = "userRequested"

        const val KEY_DISPLAY_NAME = "displayName"

        /**
         * The delete-stamp sequence read when this named run was requested (G10 §2.7), and the explicit flag a request site
         * sets when it could not read it. Written by G11-A2's request sites; absent means 0, never "unreadable" (r3 R3-2).
         */
        const val KEY_REQUEST_SEQ = "requestSeq"
        const val KEY_REQUEST_SEQ_UNREAD = "requestSeqUnread"
        /** True for a run queued by [TranscriptionScheduler.transcribeAfterCallIfEnabled]; absent on every other run. */
        const val KEY_AFTER_CALL = "afterCall"

        /**
         * Input key carrying the language picked for this one recording, encoded by
         * [TranscriptionLanguageChoice.encode]. Absent means "use the setting".
         */
        const val KEY_LANGUAGE = "language"
        const val KEY_SERVICE = "service"

        /**
         * Progress keys read by Home's transcribing pill.
         *
         * Published rather than logged: a run can last hours, and the only alternative to showing it
         * is a phone that is inexplicably warm. The name is the recording's, which the runner already
         * logs — the transcript *text* is never put anywhere outside the database.
         */
        const val KEY_COMPLETED = "completed"
        const val KEY_TOTAL = "total"
        const val KEY_CURRENT = "current"

        /** How far through the current recording, 0-100. Absent or 0 means "not known yet". */
        const val KEY_PERCENT = "percent"
    }
}
