/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.app.ActivityOptions
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import com.baba.callvault.MainActivity
import com.baba.callvault.ProcessScope
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.services.recording.CallActivity
import com.baba.callvault.services.recording.SharedStatusNotice
import com.baba.callvault.services.recording.VoipRecordingCoordinator
import com.baba.callvault.system.storage.LiveStagingFiles
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * "Restart now" after a staged restore (G17-C r3, general r2 L3). A restore asked for while Room had the database open is written
 * down ([DataRestore.Outcome.Staged]) and carried out by the first read of the NEXT process, before anything can open the database.
 * This step only makes that next process come sooner: it never moves a file itself.
 *
 * Only when idle, judged right before the process ends ([read], on the caller's IO thread):
 * - a restore is staged ([DataRestore.staged]);
 * - no call: every signal of [CallActivity.readDetailed] (our recording notice, our app-call recording, Telecom, the telephony
 *   state, a managed call, a ringing app call) reads NO and the audio mode reads NORMAL. A signal that cannot be read is not a no;
 * - no recording in this process: no recording notice, no app-call recording, no live staging file ([LiveStagingFiles]);
 * - no running worker of the recorder kind ([RECORDER_WORKERS]: the publishers, the cut-off rescue and repair, the after-call
 *   steps, the own-publish drain and the Drive copy). WorkManager's query is bounded; no answer is not "none".
 *
 * Then a relaunch of MainActivity is set with AlarmManager [RELAUNCH_DELAY_MS] from now (the backup), and RestartActivity of the
 * `:restart` process is started from this visible app ([RestartHandoff]): it ends this process, waits until it is gone and then starts MainActivity as a fresh main process, so the
 * relaunch does not depend on a background start being allowed (Android 14+). The new process is an ordinary app start: its first schema read carries out the staged restore, and CallVaultApplication
 * brings the keep-alive and the recorder back exactly as at every start. Without the tap nothing changes: the restore waits for the
 * next start, as before.
 */
object RestoreRestart {

    /** Why the restart waits. Each one has its own words on the card. */
    enum class Wait { NOTHING_STAGED, CALL, CANT_CHECK, RECORDING, NOT_SCHEDULED }

    sealed interface Readiness {
        data object Ready : Readiness
        data class Waiting(val why: Wait) : Readiness
    }

    /** What [decide] judges. [recorderWork]: the running recorder-kind workers, null when WorkManager did not answer. */
    data class Inputs(
        val staged: Boolean,
        val call: CallActivity.CallSignals,
        val recordingHere: Boolean,
        val stagingLive: Boolean,
        val recorderWork: Set<String>?,
    )

    /** The worker classes whose interruption could cost a recording or its copy (simple names, as WorkManager tags them). */
    val RECORDER_WORKERS: Set<String> = setOf(
        "CutOffRescueWorker", "WaitingRecordingsWorker", "FolderWatchWorker", "CutOffRepairWorker",
        "AfterCallDeleteWorker", "AfterCallKeepWorker", "AfterCallUnansweredWorker",
        "OwnPublishDrainWorker", "RecordingCopyWorker",
        // Not the recorder, but a kill mid-run loses its progress: a running transcription or summary is not idle either (r3 L1).
        "TranscriptionWorker", "SummaryWorker",
    )

    const val RELAUNCH_DELAY_MS = 1_500L
    private const val WORK_QUERY_TIMEOUT_MS = 2_000L

    /** The relaunch's PendingIntent request code (provisional: the coordinator registers it in AIDL-SLOTS.md). */
    const val RELAUNCH_REQUEST_CODE = 5008

    /** Test seam: the hand-over to the `:restart` process (null = start [RestartActivity]). Never set in production. */
    @Volatile
    internal var handoffOverride: ((Context) -> Unit)? = null

    /** Test seam: where the lines go (null = the always-on log). Never set in production. */
    @Volatile
    internal var lineSink: ((SafeLine) -> Unit)? = null

    /** Test seam: the running processes (null = ActivityManager's list). Never set in production. */
    @Volatile
    internal var processesOverride: ((Context) -> List<RestartHandoff.Proc>?)? = null

    /** Test seam: the live inputs (null = the real reads). Never set in production. */
    @Volatile
    internal var inputsOverride: ((Context) -> Inputs)? = null

    /** Pure: the first reason to wait, or Ready. A signal that could not be read counts as "can't check", never as idle. */
    fun decide(inputs: Inputs): Readiness {
        val call = inputs.call
        val wait = when {
            !inputs.staged -> Wait.NOTHING_STAGED
            call.strong.values.any { it == true } || call.audioMode == CallActivity.AudioModeRead.NOT_NORMAL -> Wait.CALL
            inputs.recordingHere || inputs.stagingLive || inputs.recorderWork?.isNotEmpty() == true -> Wait.RECORDING
            call.strong.values.any { it == null } || call.audioMode == CallActivity.AudioModeRead.UNREAD -> Wait.CANT_CHECK
            inputs.recorderWork == null -> Wait.CANT_CHECK
            else -> return Readiness.Ready
        }
        return Readiness.Waiting(wait)
    }

    /** The live readiness. IO thread (a bounded WorkManager query). Never throws. */
    fun read(context: Context): Readiness {
        val app = context.applicationContext
        val inputs = runCatching { inputsOverride?.invoke(app) ?: liveInputs(app) }.getOrNull()
            ?: return Readiness.Waiting(Wait.CANT_CHECK)
        return decide(inputs)
    }

    /**
     * The tap. Re-checks [read] now; when ready, sets the relaunch and then ends this process (and MainActivity's arrival by the hand-over takes the alarm back). Returns why it did not (the card
     * shows it); on success it does not return in production. IO thread.
     */
    fun restart(context: Context): Readiness {
        val app = context.applicationContext
        val readiness = read(app)
        if (readiness is Readiness.Waiting) {
            line(app, SafeLine.of(LibraryLines.SCHEMA_RESTART_WAITS, Arg.code(readiness.why)))
            return readiness
        }
        // This process must be one the :restart process may end (our uid, our package, the main process). If not, nothing starts.
        val endable = RestartHandoff.mayEnd(
            Process.myPid(), -1, Process.myUid(), app.packageName,
            runCatching { processesOverride?.invoke(app) ?: RestartHandoff.runningProcs(app) }.getOrNull(),
        )
        if (!endable) {
            line(app, SafeLine.of(LibraryLines.SCHEMA_RESTART_CANNOT_END))
            return Readiness.Waiting(Wait.NOT_SCHEDULED)
        }
        // 1. The backup alarm. 2. The hand-over, from this visible app: RestartActivity (process :restart) starts MainActivity and
        // then ends this process (and MainActivity's arrival by the hand-over takes the alarm back). A failure of either leaves this process running and the alarm taken back.
        val failure = runCatching { scheduleRelaunch(app) }.exceptionOrNull()
            ?: runCatching { (handoffOverride ?: ::startHandoff).invoke(app) }.exceptionOrNull()?.also { runCatching { cancelRelaunch(app) } }
        if (failure != null) {
            line(app, SafeLine.of(LibraryLines.SCHEMA_RESTART_NOT_SCHEDULED, Arg.cls(failure)))
            return Readiness.Waiting(Wait.NOT_SCHEDULED)
        }
        line(app, SafeLine.of(LibraryLines.SCHEMA_RESTART, Arg.count(RELAUNCH_DELAY_MS.toInt())))
        return Readiness.Ready
    }

    /**
     * MainActivity, [RELAUNCH_DELAY_MS] from now. An inexact, non-wakeup alarm: the screen is on (the user just tapped), and no
     * exact-alarm permission is needed. On Android 14 and later the creator's leave to start an activity is given explicitly; the
     * system still decides (a launch it blocks leaves the app closed, and the restore then waits for the next start, as without the
     * tap: the card says so).
     */
    internal fun scheduleRelaunch(app: Context) {
        val options = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ActivityOptions.makeBasic()
                .setPendingIntentCreatorBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                .toBundle()
        } else {
            null
        }
        val relaunch = relaunchIntent(app, options)
        val alarms = app.getSystemService(AlarmManager::class.java) ?: error("no alarm service")
        alarms.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + RELAUNCH_DELAY_MS, relaunch)
    }

    private fun relaunchIntent(app: Context, options: android.os.Bundle?): PendingIntent {
        // NEW_TASK only: a late alarm brings the existing task forward and never rebuilds a running app.
        val intent = Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(RestartHandoff.EXTRA_VIA, RestartHandoff.VIA_ALARM).putExtra(RestartHandoff.EXTRA_AT, SystemClock.elapsedRealtime())
        return PendingIntent.getActivity(app, RELAUNCH_REQUEST_CODE, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT, options)
    }

    /** Takes the backup alarm back (a failed hand-over in the old process, or MainActivity arriving by the hand-over). */
    internal fun cancelRelaunch(app: Context) {
        app.getSystemService(AlarmManager::class.java)?.cancel(relaunchIntent(app, null))
    }

    /** Starts [RestartActivity] while this app is visible (the allowed case); it starts MainActivity and ends this process. */
    private fun startHandoff(app: Context) = app.startActivity(RestartHandoff.handoffIntent(app, Process.myPid()))

    private fun liveInputs(app: Context): Inputs = Inputs(
        staged = DataRestore.staged(app).isNotEmpty(),
        call = CallActivity.readDetailed(app),
        recordingHere = SharedStatusNotice.isHeldByRecording || VoipRecordingCoordinator.isRecording,
        stagingLive = LiveStagingFiles.anyLive(),
        recorderWork = runningRecorderWork(app),
    )

    /** The running recorder-kind workers, by WorkManager's class tag; null when the query fails or does not answer in time. */
    internal fun runningRecorderWork(app: Context): Set<String>? = runCatching {
        WorkManager.getInstance(app)
            .getWorkInfos(WorkQuery.fromStates(WorkInfo.State.RUNNING))
            .get(WORK_QUERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .flatMap { it.tags }
            .map { NewerDataSkips.simpleName(it) }
            .filter { it in RECORDER_WORKERS }
            .toSet()
    }.getOrNull()

    private fun line(app: Context, line: SafeLine) = lineSink?.invoke(line) ?: DataSetAside.line(app, line)

    /**
     * MainActivity's first creation and every new intent: when this start came from "Restart now", ONE typed always-on line says by
     * which route, whether a staged restore is still left (it is applied by the first read, so after the settle), and, for the alarm,
     * that the hand-over did not complete, with the word the `:restart` process left. Off Main; never throws.
     */
    fun noteArrival(app: Context, intent: Intent?) {
        val via = RestartHandoff.freshVia(intent)
        val refused = if (via == null) RestartHandoff.routeOf(intent) else null
        // Taken out of the intent, so a later onNewIntent does not say it again; the stamp also ends a recents relaunch's copy.
        runCatching { intent?.removeExtra(RestartHandoff.EXTRA_VIA); intent?.removeExtra(RestartHandoff.EXTRA_AT) }
        if (via == null) {
            // A route that is present but expired (an alarm delivered late, a recents relaunch) leaves one line, never silence.
            if (refused != null) ProcessScope.scope.launch(kotlinx.coroutines.Dispatchers.IO) { recordStaleRoute(app, refused) }
            return
        }
        onArrival(app, via)
        ProcessScope.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatchingSuspend { SchemaGuard.settle(app) }
            recordArrival(app, via)
        }
    }

    /**
     * MainActivity arrived by [via]. Only the hand-over proves the start worked, so only it takes the backup alarm back: a headless
     * start (the keep-alive service's restart right after the kill) leaves the alarm armed to reopen the app. Never throws.
     */
    internal fun onArrival(app: Context, via: String?) {
        if (via == RestartHandoff.VIA_HANDOFF) runCatching { cancelRelaunch(app.applicationContext) }
    }

    internal fun recordStaleRoute(app: Context, route: String) {
        runCatching { line(app, SafeLine.of(LibraryLines.SCHEMA_RESTART_ROUTE_STALE, Arg.flag(route == RestartHandoff.VIA_ALARM))) }
    }

    internal fun recordArrival(app: Context, via: String?) {
        if (via != RestartHandoff.VIA_HANDOFF && via != RestartHandoff.VIA_ALARM) return
        runCatching {
            val marker = RestartHandoff.takeOutcome(app)
            val left = DataRestore.staged(app).isNotEmpty()
            val said = if (via == RestartHandoff.VIA_ALARM) {
                SafeLine.of(LibraryLines.SCHEMA_RESTART_ARRIVED_ALARM, Arg.code(marker ?: RestartHandoff.Outcome.UNKNOWN), Arg.flag(left))
            } else {
                SafeLine.of(LibraryLines.SCHEMA_RESTART_ARRIVED, Arg.flag(left))
            }
            line(app, said)
        }
    }

    internal fun resetForTest() {
        handoffOverride = null
        lineSink = null
        inputsOverride = null
    }
}
