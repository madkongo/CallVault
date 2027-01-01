/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault

import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.services.recording.echostart.OpeningFix
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import com.baba.callvault.utils.safelog.templates.SetupLines
import com.baba.callvault.services.recording.aftercall.AfterCallDecision
import android.app.Application
import com.baba.callvault.system.storage.CutOffRescueWorker
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.ShizukuBackend
import com.baba.callvault.services.recording.DaemonKeepAliveService
import com.baba.callvault.services.debug.DebugNotificationHelper
import com.baba.callvault.data.recordings.RecordingDeleter
import com.baba.callvault.system.storage.RetentionScheduler
import com.baba.callvault.system.storage.SyncScheduler
import com.baba.callvault.summary.SummaryModel
import com.baba.callvault.transcription.model.ModelRepository
import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.transcription.model.TranscriptionModelChoice
import com.baba.callvault.system.updates.UpdateScheduler
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.VoipCaptureController
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.system.health.UserStopNotice
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking

/**
 * CallVaultApplication is run when the app process is created. Can be seen as the very first entry point of the app.
 */
class CallVaultApplication : Application(), androidx.work.Configuration.Provider {
    private companion object {
        const val TAG = "CV:CallVaultApplication"

        /** How long after start an un-merge that a dead process left half-way waits before it is finished (BabApps #582). */
        const val UNMERGE_RESUME_DELAY_MS = 20_000L

        /** Old CallMonitorService notification id (pre-consolidation) — now shares 4720; cancel the stale one. */
        const val LEGACY_READINESS_NOTIF_ID = 4714

        /** Old RecorderReadinessNotifier notification id (pre-consolidation, transient launch notice). */
        const val LEGACY_LAUNCH_NOTIF_ID = 4715
    }

    /**
     * WorkManager's configuration (G17-C, design review r2 M5-5): the one place a database worker is skipped while a database is
     * newer than this build ([com.baba.callvault.data.NewerDataWorkerFactory]); every other worker is built exactly as before. The
     * manifest removes WorkManager's own initializer so this is the configuration it uses. The default process is named, so the
     * `:drive` copier process never schedules or runs work (it never initialised WorkManager before either).
     */
    override val workManagerConfiguration: androidx.work.Configuration
        get() = androidx.work.Configuration.Builder()
            .setWorkerFactory(com.baba.callvault.data.NewerDataWorkerFactory)
            .setDefaultProcessName(packageName)
            .build()

    override fun onCreate() {
        super.onCreate()
        // The `:restart` process only starts MainActivity and ends the old process (RestartHandoff). It starts nothing of the app:
        // no log, no database, no preferences, no Room, no scope.
        if (com.baba.callvault.data.RestartHandoff.isRestartProcess(Application.getProcessName())) return
        // N2-019 (G04-E): the locked-boot notice runs here BEFORE the first unlock, when credential storage cannot be read: nothing of the app starts.
        if (com.baba.callvault.services.boot.LockedBootNotice.isLockedBootProcess(Application.getProcessName())) return
        // The Drive copier runs in its own process so that Android, when Google Drive's process dies, kills
        // only that one and not the app (see DriveCopyService). Everything below belongs to the main process
        // — schedulers, the daemon link, and "a fresh process means nothing is still transcribing", which
        // would wrongly reset live work if the copier process ran it.
        if (com.baba.callvault.system.storage.DriveCopyProtocol.isCopierProcess(Application.getProcessName())) {
            // The copier process starting is itself a journal line, and an uncaught exception in it is another:
            // a process that dies at start-up (before any message) is otherwise invisible to the app.
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                com.baba.callvault.system.diagnostics.CrashJournal.record(applicationContext, thread, error)
                com.baba.callvault.system.storage.DriveCopyJournal.record(
                    applicationContext,
                    SafeLine.of(SetupLines.APP_COPIER_CRASHED, Arg.threadName(thread), Arg.cls(error)),
                    fromCopier = true,
                )
                previous?.uncaughtException(thread, error)
            }
            com.baba.callvault.system.storage.DriveCopyJournal.record(
                applicationContext,
                SafeLine.of(SetupLines.APP_COPIER_STARTED, Arg.pid(android.os.Process.myPid()), Arg.ourProcess(Application.getProcessName())),
                fromCopier = true,
            )
            return
        }
        // E1 (owner, 2026-12-08): "Hide recordings" is decided once per install, before anything reads it: ON for a new install,
        // unchanged for every existing one. Two small prefs reads and one package-info read; nothing after the first start.
        runCatching { com.baba.callvault.system.storage.HideRecordingsDefault.settle(applicationContext) }
            .onFailure { com.baba.callvault.utils.AppLogger.w("CV:HideRecordings", "Could not settle the default: ${it.javaClass.simpleName}") }
        // A new install starts on TinyASR; one that has or chose a Whisper model keeps it. After the first start: one prefs read
        // and a stat per Whisper tier.
        runCatching { TranscriptionModelChoice.settleFirstRun(AppPreferences(applicationContext), ModelRepository.modelsDir(applicationContext)) }
            .onFailure { com.baba.callvault.utils.AppLogger.w("CV:Transcribe", "Could not settle the speech model: ${it.javaClass.simpleName}") }
        AppLogger.init(applicationContext)
        // BabApps #560: the app-call name marks, loaded off the main thread now so the list never waits for them.
        com.baba.callvault.data.recordings.AppCallNames.install(applicationContext)
        // BabApps #536: a playback notice a dead process left behind has no player to answer its buttons. Main process only (after the
        // :restart, :lockedboot and :drive returns above); nothing plays at process start, so any 4755 on screen is stale.
        com.baba.callvault.services.playback.PlaybackSession.init(applicationContext)
        com.baba.callvault.services.playback.PlaybackSession.clearStaleNotice(applicationContext)
        // BabApps #576 (S10): a WorkManager foreground service the system restarted into this new process, with no run of ours behind it,
        // gets one STOP probe of our own. Main process only (the returns above); the watch only reads a static, for at most 10 s.
        com.baba.callvault.utils.ForegroundOrphanSweep.watchAppStart(applicationContext, ProcessScope.scope)
        // G17-C: the schema guard's once-per-process verdict, read on IO before anything asks on Main; and, only when the data is
        // usable, the newest version that opened it, which the "newer data" card of an OLDER build names. Never throws.
        ProcessScope.scope.launch {
            runCatchingSuspend {
                // r2 M3: an UNKNOWN database is opened for real here, once, on IO, so every later entry sees an exact verdict.
                com.baba.callvault.data.SchemaGuard.settle(applicationContext)
                if (!com.baba.callvault.data.SchemaGuard.refusedAny(applicationContext)) {
                    com.baba.callvault.data.LastRunVersion.recordIfNewer(applicationContext, BuildConfig.VERSION_CODE.toLong(), BuildConfig.VERSION_NAME)
                }
            }
        }
        // G10-F (G16-C's seam): a Drive-only move keeps the device copy of every recording a queued, running or parked transcription
        // still needs. An assignment only; it reads WorkManager when a Drive sweep asks, never here.
        com.baba.callvault.system.storage.AfterCallPendingSeam.binding = com.baba.callvault.transcription.TranscriptionPendingNames
        // G11-A2 (#441): the transcription pre-check and store read the real text-delete stamps from here on. An assignment
        // only: the database is opened (never created) at the first read.
        com.baba.callvault.transcription.DeleteStamps.reader = com.baba.callvault.transcription.DeleteStamps.RoomReader
        // W3-G13 §2.5: a request HttpsOnly refused (http without the user's OK, a refused redirect) is told on the always-on
        // log, by its cause word only. An assignment only.
        com.baba.callvault.system.net.HttpsRefusalLog.install(applicationContext)
        // The Wireless debugging ledger (who changed the switch, what the user wants) exists before anything marks a write of ours (BabApps #434).
        com.baba.callvault.integrations.adb.WdLedger.attach(applicationContext)
        // Android's refusal of Wireless debugging on this network is remembered across a process death (BabApps #434, N2-129).
        com.baba.callvault.integrations.adb.WirelessDebuggingRefusalLatch.attach(applicationContext)
        runCatching {
            com.baba.callvault.services.recording.SharedStatusNotice.clockStore = com.baba.callvault.services.recording.LiveClockPrefs(applicationContext)
        }.onFailure { setupFailure('w', SetupLines.APP_CLOCK_STORE_FAILED, it) }
        // The system lists app starts only from Android 15; keep our own list so a missed-call cause can tell whether
        // the app was running again after a stop (review C141). One small prefs write per main-process start.
        runCatching { com.baba.callvault.system.health.AppStartRing.record(applicationContext) }
            .onFailure { setupFailure('w', SetupLines.APP_START_TIME_FAILED, it) }
        // N2-019 (G04-E): the app is running, so the phone is unlocked: the lock-screen notice goes, and its one flag is rewritten for the next locked boot.
        com.baba.callvault.services.boot.LockedBootNotice.cancel(applicationContext)
        com.baba.callvault.services.boot.LockedBootMirror.write(applicationContext)
        // N2-019 r2/r3: a count of calls missed before the first unlock that could not be finished is tried once more a little after the start, on IO
        // (nothing pending: nothing read). Not at once: the fresh count of a boot goes first and a retry must never eat its hold.
        com.baba.callvault.services.boot.BootUnlockGap.scheduleRetry(applicationContext)
        // G12-A2 (N2-091, N2-088): the settings journal listens from now on, and the settings history of the gap sweep is repaired or
        // seeded off the main thread. The listener is held in a static field (the platform holds listeners weakly).
        com.baba.callvault.system.diagnostics.SettingsChangeJournal.install(applicationContext)
        ProcessScope.scope.launch { com.baba.callvault.system.diagnostics.SettingsChangeJournal.recordStart(applicationContext) }

        // BabApps #582: an un-merge a dead process left half-way is finished once the app has settled, and the person is told how it ended.
        ProcessScope.scope.launch {
            com.baba.callvault.ui.common.UnMergeResume.sweepLeftovers(applicationContext) // never throws; working folders of runs that died before publishing
            kotlinx.coroutines.delay(UNMERGE_RESUME_DELAY_MS)
            com.baba.callvault.ui.common.UnMergeResume.run(applicationContext) // never throws: it writes its own always-on line
        }

        // The recording and error channels must exist before any app-call notice or alert uses them, including on a
        // phone that never records a phone call (review N22: a missing channel crashed every app call on a vivo).
        com.baba.callvault.services.recording.RecordingNotificationHelper.ensureChannels(applicationContext)

        // G12-C: the folded not-recorded notices' saved runs, read off the main thread (a swipe on a cold start loads them itself).
        ProcessScope.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            com.baba.callvault.utils.runCatchingSuspend { com.baba.callvault.services.recording.ErrorNoticeRuns.warm(applicationContext) }
            // The first-start Home card of the http OK (G13-A carry): classifies a saved custom http server once.
            com.baba.callvault.utils.runCatchingSuspend { com.baba.callvault.system.net.HttpOkFirstStart.run(applicationContext) }
        }

        // G03-B r2 (M1): number data and the home country, once per process, on IO (a flag check afterwards).
        com.baba.callvault.utils.NumberDataWarmup.request(applicationContext)

        // Where the call audio was routed each time the handoff capture was invalidated (BabApps item 104).
        com.baba.callvault.services.recording.handoff.HandoffReceiver.routeDescriber = {
            com.baba.callvault.services.recording.handoff.AudioRouteSnapshot.describeLine(applicationContext)
        }

        // Hide Recordings is a property of the folder, and the folder can change under us: a settings
        // import, a wizard re-pick, a user deleting the marker by hand. Re-checking is one folder lookup.
        com.baba.callvault.system.storage.HideRecordings.applyAsync(applicationContext)

        // The keep-alive does not watch Shizuku itself (it only asks again while Shizuku runs), so nothing else would notice Shizuku dying while the app runs.
        com.baba.callvault.server.ShizukuLifecycleWatcher.install(applicationContext)

        // Reclaim model files no version of the app will ever use again.
        //
        // Model entries name the exact file they fetch, and `ModelRepository.delete` only removes a
        // file some *current* entry claims. So changing a model's filename — a better quantisation, a
        // newer build — leaves the old one behind, invisible to the app and impossible to remove from
        // inside it. Swapping the summariser on 2026-08-27 stranded 3.46 GB on a real phone this way.
        //
        // The whitelist is built here rather than inside the repository because this is the only place
        // that can see BOTH model families; the two share a directory, and a sweep that knew about only
        // one would delete the other. Off the main thread: this touches the filesystem.
        Thread {
            runCatching {
                val keep = TranscriptionModel.entries.map { it.fileName }.toSet() +
                    SummaryModel.entries.map { it.fileName }.toSet()
                val freed = ModelRepository.pruneOrphans(ModelRepository.modelsDir(applicationContext), keep)
                if (freed > 0L) SetupLog.i(SetupTag.CALLVAULT_APPLICATION, SafeLine.of(SetupLines.APP_MODELS_RECLAIMED, Arg.bytes(freed)))
            }.onFailure { setupFailure('w', SetupLines.APP_MODELS_PRUNE_FAILED, it) }
        }.apply { isDaemon = true; start() }

        // A downloaded update that was declined or never installed (about 70 MB) is dropped once it is no longer newer
        // than this build or a week old (review R35). Own thread, touches only cacheDir/updates, never throws.
        // The same housekeeping thread keeps the tombstone of a native crash for the debug report (BabApps item 104): file
        // work too, and one thread fewer than a thread of its own (the threading ratchet allows none new here).
        Thread {
            runCatching { com.baba.callvault.system.updates.UpdateManager.pruneStaleDownloads(applicationContext) }
                .onFailure { setupFailure('w', SetupLines.APP_DOWNLOADS_PRUNE_FAILED, it) }
            runCatching { com.baba.callvault.system.health.CrashTraceStore.saveNew(applicationContext) }
                .onFailure { setupFailure('w', SetupLines.APP_CRASH_TRACE_FAILED, it) }
            // What a process killed while correcting an app call's start left in the cache (BabApps #698).
            runCatching { OpeningFix.removeLeftovers(applicationContext) { CallEndLog.record(applicationContext, it) } }
        }.apply { isDaemon = true; name = "cv-update-cache-prune" }.start()

        // Keep or delete after the call: a reboot clears every notification and a killed process can lose
        // the steps after a hold, so each held recording gets its 24-hour check and its question back here.
        // This runs on every process start, boot included. Off the main thread: it reads a file per entry.
        Thread {
            runCatching { AfterCallDecision.reconcile(applicationContext) }
                .onFailure { setupFailure('w', SetupLines.APP_AFTERCALL_RESTORE_FAILED, it) }
        }.apply { isDaemon = true; name = "cv-after-call-restore" }.start()

        // G09-A: a stored setting of the wrong type is named (typed lines), an unambiguous one is written back once, and a lift the
        // review owed is finished. Off the main thread; each step on its own so one failing never skips the other.
        ProcessScope.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // A failure is named by its class in the always-on log: a silent failure would repeat at every start with no trace.
            com.baba.callvault.utils.runCatchingSuspend { com.baba.callvault.data.settings.StoredSettingsStart.run(applicationContext) }
                .onFailure { CallEndLog.record(applicationContext, SafeLine.of(LibraryLines.SETTINGS_CHECK_FAILED, Arg.cls(it))) }
            // FreezeLift.finishIfOwed logs its own failures (one call, or the whole lift) and never throws.
            com.baba.callvault.data.settings.FreezeLift.finishIfOwed(applicationContext)
        }

        // Two maintainer test switches were removed (BabApps item 126): clear what a phone stored for them.
        Thread {
            runCatching { AppPreferences(applicationContext).clearRetiredTestSwitches() }
                .onFailure { setupFailure('w', SetupLines.APP_TEST_SWITCHES_FAILED, it) }
        }.apply { isDaemon = true; name = "cv-retired-switches" }.start()

        // Migration: pre-consolidation builds showed readiness from THREE sources (the transient launch
        // notifier id 4715 + the post-boot CallMonitorService id 4714), duplicating the single permanent
        // keep-alive notification (id 4720). Cancel those stale ids once on startup so an updated install
        // immediately drops to ONE readiness notification instead of waiting for a reboot to clear them.
        runCatching {
            getSystemService(android.app.NotificationManager::class.java)?.apply {
                cancel(LEGACY_READINESS_NOTIF_ID); cancel(LEGACY_LAUNCH_NOTIF_ID)
            }
        }

        // The VoIP capture policy lives in the daemon and dies with it, and it must be armed BEFORE a
        // call starts — there is no arming it once a call is under way. Re-arm on every fresh daemon
        // binder. Off the binder thread: arming is a blocking IPC.
        // BabApps #562: the hook is installed here, but the replay of a recorder that was delivered before this point is posted at the END of onCreate
        // (after the mode reconcile and the start-up threads), so it never runs against a half-started application.
        val readyReplays = mutableListOf<() -> Unit>()
        wireRecorderReady(applicationContext) { readyReplays += it }

        // Push the diagnostics switch once at start as well as on every fresh binder.
        //
        // onDaemonReady only fires when a binder ARRIVES. A daemon that was already alive when the app
        // started never fires it, so it collected nothing — measured on the OP9, where a report was
        // exported at 15:00:00 and the host was not told to collect until 15:00:09, when the user
        // happened to toggle logging. The report said "Recorder host lines: none" for a daemon that had
        // been running throughout.
        Thread {
            runCatching { RecorderBackend.syncDiagnostics(applicationContext) }
                .onFailure { setupFailure('d', SetupLines.APP_DIAG_SYNC_FAILED, it) }
        }.apply { isDaemon = true; name = "cv-diag-sync" }.start()

        // Re-assert the "debug logging is on" reminder if the user left logging enabled across an
        // app restart, so the nudge to turn it back off survives process death.
        runCatching { DebugNotificationHelper.sync(applicationContext) }
            .onFailure { setupFailure('w', SetupLines.APP_DEBUG_NOTIF_FAILED, it) }

        // The phone's free space (review R2): one stat call, off the main thread; warns once when it runs low.
        // Not periodic: app start and each call start are the only moments it reads.
        Thread {
            com.baba.callvault.system.storage.FreeSpaceMonitor.check(applicationContext, logLine = false)
        }.apply { isDaemon = true; name = "cv-free-space" }.start()

        // Reconcile the daily retention sweep with the saved prefs (schedules it when retention is on,
        // cancels it when off). Idempotent; ensures the sweep persists across reinstalls/reboots.
        runCatching { RetentionScheduler.apply(applicationContext) }
            .onFailure { setupFailure('w', SetupLines.APP_RETENTION_FAILED, it) }

        // Reconcile the daily update check with the saved prefs (same idempotent pattern), then run
        // an immediate throttled check so a new release surfaces on app open, not just once a day.
        runCatching {
            UpdateScheduler.apply(applicationContext)
            UpdateScheduler.checkNowIfDue(applicationContext)
        }.onFailure { setupFailure('w', SetupLines.APP_UPDATE_SCHED_FAILED, it) }

        // Reconcile the periodic cloud sweep too. It was only ever applied when the wizard was
        // *finished*, while the cadence pref is written the moment it is tapped — so backing out of the
        // wizard (or being killed in it) could leave a scheduled sweep behind for a cadence the app no
        // longer uses, batch-uploading alongside the per-recording copy.
        // The settings snapshot for a phone move: note an old phone's offer BEFORE anything writes a setting, then keep it current.
        runCatching { com.baba.callvault.system.settings.TransferSnapshot.noteFirstLaunch(applicationContext) }
        runCatching { com.baba.callvault.system.settings.TransferSnapshot.install(applicationContext) }
        // Stars, tags and merge outputs marked before the user block existed get their block written, resumably (BabApps #431).
        com.baba.callvault.data.userdata.UserSidecarBackfill.schedule(applicationContext)
        // G02-E2: the one-time look for 2.5.1's cut-off recordings (a minute after start, cheap once done), and their repair queue.
        com.baba.callvault.system.storage.repair.RepairScanWorker.schedule(applicationContext)
        // A delete the user made that a process death interrupted is finished now (BabApps #258, #431).
        RecordingDeleter.scheduleDrain(applicationContext)
        // The trash (#539): the daily timed empty (unique, KEEP; F19), and one run now that finishes a trash, restore or empty a
        // process death interrupted (F1, F2), then the due entries and the low-space check. WorkManager work, never the call path.
        com.baba.callvault.data.trash.TrashEmptyWorker.schedule(applicationContext)
        com.baba.callvault.data.trash.TrashEmptyWorker.runOnce(applicationContext)
        // Own calls whose catalog write failed (G16 §4.2): retried while the own-publish ledger holds any (Q35). One small file read.
        com.baba.callvault.data.recordings.OwnPublishDrain.scheduleIfPending(applicationContext)
        // Note saves that failed in an earlier process (G11-A, #268): retried now, on the writer's own IO consumer.
        com.baba.callvault.data.UserWrites.retryPending(applicationContext)
        // Transcript-sidecar to-dos owed from an earlier process (G11-A r3): queued again unless the check gave up this boot.
        ProcessScope.scope.launch {
            com.baba.callvault.utils.runCatchingSuspend { com.baba.callvault.system.interop.SidecarMarks.scheduleIfOwed(applicationContext) }
        }
        // Text deletes (G11-A2, #441): sidecar clean-ups owed from an earlier process are queued again, and old delete stamps
        // pruned. Only when transcripts.db exists (never created to look, L1); one indexed count.
        ProcessScope.scope.launch {
            com.baba.callvault.utils.runCatchingSuspend { com.baba.callvault.data.transcripts.LibraryTextDeleter.atAppStart(applicationContext) }
        }
        runCatching { SyncScheduler.apply(applicationContext) }
            .onFailure { setupFailure('w', SetupLines.APP_SYNC_SCHED_FAILED, it) }

        // Release any transcript row left RUNNING by a run that no longer exists. A cancelled or
        // killed worker cannot tidy up after itself — whisper sits inside a blocking native call, so
        // the interruption may never reach the Kotlin that would reset the row. Left alone the row
        // shows an untappable spinner for ever, and the queue skips RUNNING so no automatic sweep
        // would rescue it either. A fresh process means nothing from before is still transcribing.
        // A waiting transcription starts when the run or model it waited for is done, not after its back-off (G10 §3.9).
        com.baba.callvault.transcription.TranscriptionKick.install(applicationContext)
        Thread {
            // One blocking bridge for both steps on this start-up thread (the threading guard allows exactly one here).
            // The second step settles finished transcripts whose recording could not be confirmed when stored (G10 §2.2 step 4).
            runCatching {
                runBlocking {
                    // Each step on its own: a failure in one never skips the other. The queue's pass is prune -> release ->
                    // kick, in that order (G10 §3.7, r3 R3-1).
                    val released = runCatchingSuspend { com.baba.callvault.transcription.TranscriptionAppStart.run(applicationContext) }
                        .getOrElse { setupFailure('w', SetupLines.APP_RELEASE_ROWS_FAILED, it); 0 }
                    runCatchingSuspend { com.baba.callvault.transcription.RunStore.settlePending(applicationContext) }
                        .onFailure { SetupLog.w(SetupTag.CALLVAULT_APPLICATION, SafeLine.of(SetupLines.APP_SETTLE_FAILED, Arg.cls(it))) }
                    released
                }
            }
                .onSuccess { if (it > 0) SetupLog.i(SetupTag.CALLVAULT_APPLICATION, SafeLine.of(SetupLines.APP_ROWS_RELEASED, Arg.count(it))) }
                .onFailure { setupFailure('w', SetupLines.APP_RELEASE_ROWS_FAILED, it) }
        }.start()

        // The phone profile (maker, ROM, settings that decide whether calls are recorded) goes to the always-on log
        // only when it or the active phone rules changed. Once per process start; no periodic work. Reads only.
        Thread {
            // The grant, looked at once per start and tied to this install (W3-G08 §5.1): the "an update removed it" claim reads it.
            com.baba.callvault.system.permissions.GrantObservations.observe(applicationContext)
            com.baba.callvault.system.phone.PhoneProfileReport.evaluateAtStart(applicationContext)
        }
            .apply { isDaemon = true; name = "cv-phone-profile" }.start()

        // Is the recording folder still there (review C98)? Off the main thread; Home and readiness read the result.
        // Also keeps the periodic check and saves calls kept while the folder was not usable (review N5).
        com.baba.callvault.system.storage.FolderProtection.installInBackground(applicationContext)

        // Tell the user once if the previous process ended because they stopped the app (BabApps item 115). On the same thread, at
        // EVERY main-process start (R4-L1, not behind the privileged-transport gate): a #469 hand-off record left by a process that
        // died during a call is decided and told (a prefs read; nothing when there is none).
        Thread {
            runCatching { UserStopNotice.onAppStart(applicationContext) }
                .onFailure { setupFailure('w', SetupLines.APP_USERSTOP_FAILED, it) }
            // G07-D (§5.3): what the system's exit records say, counted as events; the uncounted line and the force-stop and kill lines.
            // Never throws: its own failure is one typed line in the always-on log.
            com.baba.callvault.system.health.ExitReports.onAppStart(applicationContext)
            runCatching { com.baba.callvault.services.recording.AppCallMissWatch.checkLeftover(applicationContext, atStart = true) }
                .onFailure { setupFailure('w', SetupLines.APP_HANDOFF_CHECK_FAILED, it) }
            // BabApps #533: the first time the phone's own cleaner closed us is told here (card + one notification), never silent. LAST on this
            // thread: it may wait up to 3 s for the recorder's binder (the recorder's fact decides the card), and the checks above must not wait.
            runCatching { com.baba.callvault.system.health.OemKillNoticeRunner.onAppStart(applicationContext) }
                .onFailure { SetupLog.w(SetupTag.CALLVAULT_APPLICATION, SafeLine.of(SetupLines.APP_OEMNOTICE_FAILED, Arg.cls(it))) }
        }.apply { isDaemon = true }.start()

        // If ADB was already paired, proactively bring up the persistent recorder daemon in the
        // background: this (transiently) enables Wireless debugging if needed, launches the daemon,
        // waits for its binder, then turns WD back OFF — so the app is recording-ready over binder and
        // WD is off when idle, with no user action. Best-effort; the call path also ensures it on demand.
        // Reconcile the opt-ins with what the CURRENT mode can do, not only when the mode changes.
        // Someone already in Shizuku mode when this shipped never goes through a switch, so their
        // VoIP and resilient-recording switches would stay on while being unable to work — measured
        // on the OP9, where handoff was still enabled after a mode round trip. Only ever turns things
        // off, and only what the mode cannot do, so it is safe to run on every start.
        runCatching {
            val prefs = AppPreferences(applicationContext)
            val mode = prefs.getPrivilegedMode()
            // Both directions, for the same reason the disable runs here: a mode change that was
            // interrupted — or that happened before this app version — never completed its reconcile.
            // Restoring is a no-op in a mode that still cannot do the thing, and keeps the record.
            val restored = prefs.restoreWhatModeCanDoAgain(mode)
            if (restored.isNotEmpty()) {
                SetupLog.i(SetupTag.CALLVAULT_APPLICATION, SafeLine.of(SetupLines.APP_MODE_RESTORED, Arg.code(mode), Arg.list(restored.map { Arg.code(it) }, ListSep.COMMA)))
            }
            val turnedOff = prefs.disableWhatModeCannotDo(mode)
            if (turnedOff.isNotEmpty()) {
                SetupLog.i(SetupTag.CALLVAULT_APPLICATION, SafeLine.of(SetupLines.APP_MODE_TURNED_OFF, Arg.count(android.os.Build.VERSION.SDK_INT), Arg.list(turnedOff.map { Arg.code(it) }, ListSep.COMMA)))
            }
            // The ones the Android version rules out are said out loud, once (backlog #1) — the user chose them.
            val tooOld = turnedOff.filterNot { it.isAvailableOn(android.os.Build.VERSION.SDK_INT) }
            if (tooOld.isNotEmpty()) {
                SilentFailureNotifier.noteTurnedOffForAndroidVersion(
                    applicationContext,
                    tooOld.mapNotNull { capabilityLabel(it)?.let(::getString) },
                )
            }
        }.onFailure { setupFailure('w', SetupLines.APP_CAPABILITY_FAILED, it) }

        // The ring listener that lets an incoming app call be told from an outgoing one (BabApps item 113).
        // After the reconcile, so it never approves the listener for app calls the reconcile just turned off
        // (review C19); queued off the main thread, since it may wait minutes for the recorder host.
        com.baba.callvault.services.recording.VoipRingListenerAccess.requestSync(applicationContext)

        // In standalone mode, make sure no Shizuku user service is left running. One bound with
        // daemon(true) outlives the app and even survives an app update, so a phone that used Shizuku
        // once can otherwise carry a second shell-uid recorder for ever — and either of them may hold
        // the binder the app talks to. Observed on the OP9: two com.baba.callvault:recorder processes
        // still alive while the app was recording through its own ADB daemon.
        //
        // Safe to run unconditionally: stop() is a no-op when there is nothing to remove.
        runCatching {
            val startPrefs = AppPreferences(applicationContext)
            val startMode = startPrefs.getPrivilegedMode()
            // First, so the stop below (standalone) or the bind (Shizuku) settles a debt an earlier process left, and says how (BabApps #519).
            ShizukuBackend.attach(applicationContext)
            // stop() moves itself off the main thread (its ping is bounded but can take a second; BabApps #505).
            if (!startMode.needsShizuku) ShizukuBackend.stop(remove = true)
            // Standalone too (owner decision 2026-11-22): a force-stop cancels the keep-alive's sticky restart, and Android
            // revives the process only to re-bind a listener; without this it stayed without its foreground service and
            // was frozen mid-call-end. A refused background start is caught and logged inside start() (ForegroundStartGuard).
            if (com.baba.callvault.services.recording.KeepAlivePolicy.shouldStartAtAppStart(startMode, startPrefs.isPrivilegedTransportSetUp())) {
                // Also on every start, not only on a switch: a keep-alive can outlive the process that
                // started it, and the foreground service is what keeps Android from hibernating the app. It runs in Shizuku mode too (process anchor, P1a); start() logs the decision once per change.
                DaemonKeepAliveService.startAtAppStart(applicationContext)
            }
        }.onFailure { setupFailure('d', SetupLines.APP_NOTHING_LEFT, it) }

        // Shizuku mode's Wi-Fi join watch (in the recorder): set it to match, if a recorder is already connected; a
        // recorder that connects later is armed by onDaemonReady (review N15).
        runCatching { com.baba.callvault.services.recording.WifiJoinWatch.sync(applicationContext) }
            .onFailure { setupFailure('w', SetupLines.APP_WIFI_WATCH_FAILED, it) }

        // isPrivilegedTransportSetUp, not isAdbPaired: a Shizuku user never pairs, and gating on
        // pairing meant the app never bound Shizuku at startup — so the first call after a cold
        // start raced an unbound recorder.
        if (AppPreferences(applicationContext).isPrivilegedTransportSetUp()) {
            Thread {
                // BabApps #538: the start-up window of this boot opens here when nothing opened it yet; a process restarted inside it finds it and judges it (a window that
                // ran out while no process was up still tells). Before the bring-up below, so its failed runs are counted.
                runCatching {
                    if (!com.baba.callvault.services.boot.StartupWindow.openAtAppStart(applicationContext)) com.baba.callvault.services.boot.StartupNotices.requestJudge(applicationContext)
                }.onFailure { setupFailure('w', SetupLines.APP_WARMUP_FAILED, it) }
                // The boot count, once per process, for the cut-off repair's elapsed reading (G02-E §3c.3), off the call path.
                com.baba.callvault.system.storage.repair.CaptureClock.prime(applicationContext)
                // Raws an earlier process kept unfinished, or left pending, are queued again (G02-E §4a: the queue is on disk).
                com.baba.callvault.system.storage.repair.CutOffRepairWorker.kickIfPending(applicationContext)
                // Warm the persistent daemon in the background so the app is recording-ready over binder.
                // Readiness ("starting up… → ready to record") is surfaced by the SINGLE persistent
                // DaemonKeepAliveService notification — no separate notifier here, which previously
                // produced a DUPLICATE readiness notification alongside the keep-alive one.
                // A hand-over the previous process left ASKED or STARTED is told once (its outcome is unknown), then cleared.
                runCatching { com.baba.callvault.server.SideloadHandoverWiring.reportLeftMark(applicationContext) }
                val started = runCatching { RecorderBackend.ensureRunning(applicationContext) }
                    .onFailure { setupFailure('w', SetupLines.APP_WARMUP_FAILED, it) }
                    .getOrDefault(false)
                // Clear only; never warn from here. The boot path raises the warning because nobody
                // is looking then — but the app being open IS someone looking, and the Home status
                // card already explains it in place. What must not happen is a warning from a
                // previous boot outliving the problem and teaching the user to ignore the next one.
                if (started) {
                    SilentFailureNotifier.clearRecorderUnavailable(applicationContext)
                    runCatching { com.baba.callvault.services.boot.StartupNotices.onRecorderReady(applicationContext, com.baba.callvault.services.boot.StartupNotices.ReadySource.APP_START) }
                }
                // A recorder still recording for a process that is gone (the phone killed CallVault mid-call):
                // stopped when no call is up so its file is rescued, kept when it may be the live call's (C2, Q25).
                if (started) {
                    runCatching { com.baba.callvault.services.recording.OrphanRecorderSession.settle(applicationContext, com.baba.callvault.services.recording.SettleTrigger.APP_START) }
                        .onFailure { setupFailure('e', SetupLines.APP_ORPHAN_FAILED, it, true) }
                }
                ProcessScope.scope.launch {
                    SilentFailureNotifier.checkSyncHealth(applicationContext)
                }
                // A recording left behind by a call the phone cut off, e.g. by killing this process mid-call.
                // Only when something is staged (review R17); call end queues it again.
                CutOffRescueWorker.scheduleAtStartIfNeeded(applicationContext)
            }.apply { isDaemon = true }.start()
        }

        // The recorder that came before this onCreate had no hook to run its work (the VoIP arm above all): run it now, once, off the main thread.
        // A recorder delivered since runs its own work live, and the compare-and-set in RecorderConnection keeps it to one run per delivery.
        readyReplays.forEach { replay -> ProcessScope.scope.launch { replay() } }
    }

    /** The Settings label of a switch a version gate can turn off; see [ModeCapability.minSdk]. */
    private fun capabilityLabel(capability: com.baba.callvault.data.ModeCapability): Int? = when (capability) {
        com.baba.callvault.data.ModeCapability.VOIP_RECORDING -> R.string.settings_voip_recording_label
        com.baba.callvault.data.ModeCapability.RESILIENT_RECORDING -> R.string.settings_handoff_persist_label
        else -> null
    }
}

/**
 * Installs the app's per-binder work on [RecorderConnection] (see [RecorderConnection.onDaemonReady]) and hands the replay of a recorder that was
 * delivered BEFORE the hook to [post]. Top level so the unit-test application wires the same thing as [CallVaultApplication.onCreate].
 *
 * A recorder's hand-over through RecorderBinderProvider runs before onCreate (a provider is created first), so that binder found no hook: the VoIP policy
 * was never armed, nor the call watch (emulator journey 2026-12-10, BabApps #562, #460). The replay runs the whole per-binder work once for the
 * delivery, with its own arrival time and hand-over flag.
 */
internal fun wireRecorderReady(app: android.content.Context, post: (() -> Unit) -> Unit) {
    RecorderConnection.installDaemonReadyHook(app, { rec -> onDaemonReady(app, rec) }, post)
}

/**
 * What the app does on every fresh recorder binder (see [RecorderConnection.onDaemonReady]). Top level so the unit-test
 * application can wire the same hook without running the rest of [CallVaultApplication.onCreate] (N27).
 */
internal fun onDaemonReady(applicationContext: android.content.Context, rec: RecorderConnection.ReadyRecord) {
    // The recorder this work is FOR (never re-read from the holder: a replay can run after a newer recorder was delivered, which has its own turn).
    val svc = rec.service
    fun step(which: ReadySteps.Step, block: () -> Unit) = ReadySteps.run(applicationContext, which, block)
    // BabApps #500: stamped first, so a start that races this connection already sees that the recorder came up after the call was detected.
    // A replay stamps only when the recorder was not already armed (see FreshBinderStamp), and asks before the arm below changes the answer.
    val stampNow = { com.baba.callvault.services.recording.VoipStartRecovery.noteFreshBinder(android.os.SystemClock.elapsedRealtime()) }
    if (!rec.replayed) step(ReadySteps.Step.FRESH_BINDER, stampNow)
    // The VoIP policy lives in the recorder and must be armed BEFORE a call starts, and there is no later chance, so it is the first real step: nothing
    // below (a throw, a slow bounded read) may be the reason a recorder stays unarmed for its whole life (BabApps #562 round 2).
    // D3-1: re-armed on every fresh binder when app calls are on, or when carrier recording wants the loopback policy for Wi-Fi calls (never at call time).
    step(ReadySteps.Step.VOIP_REARM) {
        // On a replay the stamp is this step's to write: by the arm thread after its armed read, or here (round 3, F6) when no thread was handed it (nothing
        // to arm, the policy read threw, the thread did not start). Whatever the reason, a replayed recorder is never left with no stamp at all.
        var stampHandedOff = false
        try {
            if (com.baba.callvault.services.recording.LoopbackArmPolicy.read(applicationContext).wanted) {
                Thread {
                    // The stamp time is read after the armed read, right before the arm (round 3, F5).
                    if (rec.replayed) ReadySteps.run(applicationContext, ReadySteps.Step.FRESH_BINDER) {
                        FreshBinderStamp.noteReplay(applicationContext, svc) { com.baba.callvault.services.recording.VoipStartRecovery.noteFreshBinder(it) }
                    }
                    runCatching { VoipCaptureController.sync(applicationContext, svc) }
                        .onFailure { setupFailure('w', SetupLines.APP_VOIP_REARM_FAILED, it) }
                }.apply { isDaemon = true; name = "cv-voip-rearm" }.start()
                stampHandedOff = true
            }
        } finally {
            // Nothing arms here, so there is no arm state to ask about: stamped as before (the strict side).
            if (rec.replayed && !stampHandedOff) stampNow()
        }
    }
    // Design 2026-12-10 §5.6: arm the recorder's call watch on every fresh binder; nothing at all while the kill switch is off.
    step(ReadySteps.Step.CALL_WATCH) { com.baba.callvault.services.recording.callwatch.CallWatchArming.onDaemonReady(applicationContext, svc) }
    step(ReadySteps.Step.TRUST_JOIN) { com.baba.callvault.integrations.adb.TrustJoinWiring.connected(applicationContext) } // BabApps #554 trigger CONNECT
    step(ReadySteps.Step.OUTAGE) { com.baba.callvault.services.recording.OutageNoticeLedger.orNull(applicationContext)?.let { runCatching { it.onLive() } } } // M-8: a live recorder ends the outage
    // W3-G13 §3.4, §17.4: the host pid read. It warms the recorder's caller-identity proof for our uid (off the call path, once per binder) and gives a
    // Shizuku-hosted recorder's pid (a standalone one was recorded by the delivery). Since BabApps #562 round 2 it is no longer the first transaction on a
    // fresh binder: the VoIP arm (and on a replay its armed read) and the call watch may reach the recorder first, so the arm asks again on an identity
    // timeout itself (VoipCaptureController.armOnce, round 3 F1) rather than relying on this warm-up.
    step(ReadySteps.Step.HOST_PID) {
        com.baba.callvault.integrations.adb.BoundedCall.run(com.baba.callvault.integrations.adb.BoundedName.RECORDER_LEVEL, com.baba.callvault.server.RecorderApiLevel.PREFETCH_CAP_MS, { SetupLog.w(SetupTag.CALLVAULT_APPLICATION, it) }) {
            val pid = runCatching {
                com.baba.callvault.server.RecorderIdentityRetry.call(tell = false) { svc.diagnosticDump(com.baba.callvault.server.SecurityLast.HOST_PID_KEY, null) }
            }.getOrNull()?.toIntOrNull()?.takeIf { it > 0 }?.also { RecorderConnection.noteHostPid(svc, it) }
            // Round 1, finding 9: what the recorder refused or held back since it started reaches the always-on log here, once per held binder (the
            // recorder's own log depends on the debug-logging state, and a held delivery otherwise looks to the app like "binder not delivered").
            runCatching {
                com.baba.callvault.server.RecorderIdentityRetry.call(tell = false) { svc.diagnosticDump(com.baba.callvault.server.SecurityLast.DUMP_KEY, null) }
            }.getOrNull().let(com.baba.callvault.server.SecurityLast::parse)
                ?.also { com.baba.callvault.system.diagnostics.TrustLog.securityLast(applicationContext, it) }
            pid ?: 0
        }
    }
    // A fresh host collects nothing until it is told to. Cheap, and for THIS recorder, so a daemon that relaunched mid-session is logging again.
    step(ReadySteps.Step.DIAGNOSTICS) { RecorderBackend.syncDiagnostics(applicationContext, svc) }
    // G02-E §2c: the recorder's API level, read once per fresh binder here, so the call start rarely pays the probe. Bounded.
    step(ReadySteps.Step.API_LEVEL) { com.baba.callvault.server.RecorderApiLevel.prefetch(svc) { SetupLog.w(SetupTag.CALLVAULT_APPLICATION, it) } }
    // Shizuku mode's Wi-Fi join watch lives in the recorder and dies with it: arm it on every fresh binder
    // (review N15). Async, and a no-op unless Shizuku mode and the setting are on.
    step(ReadySteps.Step.WIFI_WATCH) { com.baba.callvault.services.recording.WifiJoinWatch.sync(applicationContext) }
    // A ring listener sync that could not reach the host is retried now (review C19). Non-blocking.
    step(ReadySteps.Step.RING_LISTENER) { com.baba.callvault.services.recording.VoipRingListenerAccess.onHostConnected() }
    // An app call whose start found no recorder is started now, once, if it is still up (G03-A §2.5). Non-blocking: it posts.
    step(ReadySteps.Step.START_RECOVERY) { com.baba.callvault.services.recording.VoipStartRecovery.recorderConnected() }
    // BabApps #579: a normal-mode candidate waiting for its host is judged now, not at the end of its wait. It only asks the judge to look again:
    // the judge reads RecorderConnection.service itself when it runs, so a replayed ready step costs at most one early judge. START_RECOVERY above
    // posts to the detector's looper first, this posts after it (same looper, FIFO), so a late start is handed over before the judge runs.
    step(ReadySteps.Step.JUDGE_PULL) { com.baba.callvault.services.recording.VoipJudgePull.hostConnected() }
    // The recorder may put CallVault on the battery allow-list when the user did not turn it off (BabApps #421). Queued: this may run on a binder thread.
    step(ReadySteps.Step.BATTERY_LIST) { com.baba.callvault.system.battery.BatteryAllowList.requestPass(applicationContext, throttled = false) }
    // G04-D2 §2.10, §2.9: told once per fresh binder, AFTER the VoIP re-arm has started and with its reads off this thread (a live delivery runs this inside
    // the swap's write lock; a replay runs on a worker). The hand-over flag and the arrival time are the delivery's own, from its record.
    step(ReadySteps.Step.HANDOVER) {
        com.baba.callvault.server.SideloadHandoverWiring.onDaemonReady(
            applicationContext, svc, arrivedByHandover = rec.byHandover, arrivedAt = rec.arrivedAt, replayed = rec.replayed,
        )
    }
    // BabApps #701: a crash after the recorder's start, and the calls its watch saw while the app was away. Last, on a pool thread, never while a call is up.
    step(ReadySteps.Step.LEFTOVERS) {
        ProcessScope.scope.launch { ReadySteps.run(applicationContext, ReadySteps.Step.LEFTOVERS) { com.baba.callvault.services.recording.RecorderLeftovers.read(applicationContext, svc) } }
    }
}

/**
 * The threading policy's "Process" scope, owned by [CallVaultApplication]: it lives as long as the process and is never
 * cancelled. For work that must outlive every screen (a user's note save, a health check at start). IO, supervised, so
 * one failing job never cancels the others.
 */
object ProcessScope {
    val scope: CoroutineScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
}

/** A start-up step that failed: the line is the template, the failure is its class and our first frame ([Arg.failure]); [withThrowable] also hands the exception to the debug log. */
private fun setupFailure(level: Char, line: SetupLines, t: Throwable, withThrowable: Boolean = false) {
    val typed = SafeLine.of(line, Arg.failure(t))
    val cause = if (withThrowable) t else null
    when (level) {
        'd' -> SetupLog.d(SetupTag.CALLVAULT_APPLICATION, typed, cause)
        'e' -> SetupLog.e(SetupTag.CALLVAULT_APPLICATION, typed, cause)
        else -> SetupLog.w(SetupTag.CALLVAULT_APPLICATION, typed, cause)
    }
}
