/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.testing

/**
 * Process-wide production state that a test JVM must not carry from one test to the next, reset before EVERY Robolectric test: Robolectric
 * makes a new [com.baba.callvault.TestApplication] for each test and its onCreate calls [resetAll]. Kept beside IsolatedDbRule and
 * IsolatedWorkManagerRule (the shared test isolation).
 *
 * - The revival's trace gates (AdbShell): their windows run on elapsedRealtime, which Robolectric holds still, so inside one fork the
 *   20-lines-per-window budget never refills and a later class's revival lines were dropped (G04-B round 4, WdRedactedReadWiringTest).
 * - FirstUnlock: BootReceiverTest's real BOOT_COMPLETED notes an unlock at the shadow clock, which never moves, so every later test in the
 *   fork sat inside the 60 s revert window and an off after our on was put down to Android (WdAttributionWiringTest, G12B2 r1).
 * - G04-C's pairing / connect-port statics, the BoundedCall slots (a hung worker keeps its slot for the whole fork) and the first own
 *   switch-on write: see the block in resetAll.
 * - G05-D: the Shizuku host probe's back-off and stamps, and the retire count its readiness row follows (both process-wide, a test JVM runs many "processes").
 * - The idle stray check's throttle and last-said key (IdleStrayCheck): without a reset a test inside the 20 minutes of an earlier one reads nothing.
 * - The setup journal's file: it is one object for the whole sandbox, so a leftover thread of an earlier class could write a whole,
 *   valid line into the next test's journal (SetupJournalSealedByOldSuccessTest, 2026-11-28). Tests that use it call init() first.
 */
object SharedStateReset {
    fun resetAll() {
        // BabApps #576: most tests queue after-call runs and need them queued; the hold tests switch the real check back on.
        com.baba.callvault.transcription.TranscriptionScheduler.nothingCanTranscribe = { _, _ -> false }
        com.baba.callvault.transcription.TranscriptionHolds.existingRecordings = { null }
        // BabApps #576 r6: every promotion seam back to its default, then the permissive test world (no real Processor, no real STOP).
        com.baba.callvault.utils.ForegroundTestWorld.reset()
        com.baba.callvault.transcription.ModelWaitingNotice.resetForTest()
        // BabApps #576 M4: the model hold log's cache is process-wide (its file is per test sandbox).
        com.baba.callvault.transcription.ModelHoldLog.resetForTest()
        com.baba.callvault.transcription.TranscriptionEngineChoice.resetKeyCheckForTest()
        // BabApps #576 round 4: the release's "clear pending" keys and the parking's pending tombstones are process-wide.
        com.baba.callvault.transcription.TranscriptionHolds.resetForTest()
        com.baba.callvault.transcription.TranscriptionParking.resetForTest()
        com.baba.callvault.services.recording.callswitch.CallSwitchEnable.overrideForTest(null)
        com.baba.callvault.integrations.adb.AdbShell.forgetTraceGatesForTest()
        com.baba.callvault.integrations.adb.FirstUnlock.forgetForTest()
        // G04-C: the new process-wide state of the pairing and connect-port work. PairingRun.live is left alone on purpose: a reset
        // under a still-hung handshake worker would let its late release take the count below zero and lift the cap; its own tests
        // wait for it to drain, and no Robolectric test starts a handshake.
        com.baba.callvault.integrations.adb.BoundedCall.forgetForTest()
        com.baba.callvault.integrations.adb.AdbShell.forgetFirstOwnOnWriteForTest()
        com.baba.callvault.integrations.adb.ConnectPortFinder.forgetForTest()
        com.baba.callvault.integrations.adb.AdbPairingService.forgetForTest()
        com.baba.callvault.integrations.adb.AdbMdns.forgetForTest()
        com.baba.callvault.utils.SetupJournal.forgetForTest()
        // G02-D2 (#400): the takeover's call state (mute/hold from the service tick) and the receiver's per-call takeover state are process-wide.
        com.baba.callvault.services.recording.handoff.TakeoverCallState.resetForTest()
        com.baba.callvault.services.recording.handoff.HandoffReceiver.resetTakeoverForTest()
        // G17-C: the schema guard's verdicts are once per process; a test JVM runs many "processes".
        com.baba.callvault.data.SchemaGuard.resetForTest()
        com.baba.callvault.server.ShizukuHostProbe.shared.resetForTest()
        // The bring-up caller a test named (RecorderBackend.callerOverride) must not name the caller of the next test; production reads the stack.
        com.baba.callvault.server.RecorderBackend.callerOverride = null
        com.baba.callvault.server.ShizukuRecorderHealth.forgetRetiresForTest()
        // G08-A1: the once-per-process unreadable-input lines of the setup-items reader.
        com.baba.callvault.onboarding.SetupItemsOff.forgetForTest()
        // G02-D (#396): the idle stray look's throttle and its "said once" key are process-wide.
        com.baba.callvault.services.recording.IdleStrayCheck.resetForTest()
        // G07-E: the stored USB-debugging reading, its last-attempt stamp and generation.
        com.baba.callvault.integrations.adb.UsbDebuggingShellRead.forgetForTest()
        // G11-C: the process-wide waveform decode right and the page draws that failed this run.
        com.baba.callvault.data.waveform.WaveformDecodePermit.forgetForTest()
        com.baba.callvault.data.waveform.RecordingExtrasRepository.forgetPageDrawFailuresForTest()
        // G06-C: the once-per-process line of the grant skip (N2-062).
        com.baba.callvault.integrations.adb.AdbShell.forgetGrantSkipForTest()
        // G12-C: the folded notices' loaded runs, the live call keys with their alerts, the once-flags of the blocked-channel announcement and the
        // buzz-state failure line, and the test seams of the channel and buzz readers.
        com.baba.callvault.services.recording.ErrorNoticeRuns.forgetForTest()
        com.baba.callvault.services.recording.CallKeys.resetForTest()
        com.baba.callvault.services.recording.RecordingNotificationHelper.resetErrorHistoryForTest()
        com.baba.callvault.system.health.ChannelState.readerOverride = null
        com.baba.callvault.services.recording.BuzzGate.readerOverride = null
        // G08-C: the maker-screen probe's per-process verdict and the once-per-process lines of the probe and of the Home tip.
        com.baba.callvault.system.phone.MakerBackgroundScreens.forgetForTest()
        com.baba.callvault.system.phone.MakerStepsTip.forgetForTest()
        // G12-A2: the settings journal's listener, its collected burst and its scheduler are process-wide.
        com.baba.callvault.system.diagnostics.SettingsChangeJournal.forgetForTest()
        com.baba.callvault.data.health.HistoryWrites.forgetForTest()
        com.baba.callvault.integrations.adb.ShutdownWdReceiver.readingBudgetMs = com.baba.callvault.integrations.adb.ShutdownWdReceiver.READING_BUDGET_MS
        com.baba.callvault.integrations.adb.ShutdownWdReceiver.resetReadingWriter()
        // G13-C: the recorder's trust: the cached install secret, the fallback launch window, the told state, this process's view of its own
        // launch, the recorder's refusal counters, the swap gate's lock, the successor nonce and the held pid with its death hook.
        com.baba.callvault.server.RecorderTrustStore.forgetForTest()
        com.baba.callvault.server.FallbackLaunchWindow.forgetForTest()
        com.baba.callvault.server.TrustNotices.forgetForTest()
        com.baba.callvault.server.DaemonTrust.forgetForTest()
        com.baba.callvault.server.SecurityLast.forgetForTest()
        com.baba.callvault.server.SwapStartGate.endSwap()
        com.baba.callvault.server.RespawnHandshake.shared.cancel()
        com.baba.callvault.server.RecorderConnection.forgetHostPidForTest()
        // BabApps #562: the newest delivery's ready record, kept for a replay, belongs to the test that made it.
        com.baba.callvault.server.RecorderConnection.resetReadyForTest()
        com.baba.callvault.ReadySteps.forgetForTest()
        com.baba.callvault.services.recording.VoipStartRecovery.resetFreshBinderForTest()
        com.baba.callvault.server.DeliveryGuard.forgetForTest()
        // G08-D: the once-per-process line of an unreadable grant observation.
        com.baba.callvault.system.permissions.GrantObservations.forgetForTest()
        // G15-C2: the capture self-test's one-at-a-time latch and its real-arm flag.
        com.baba.callvault.server.CaptureSelfTestGate.forgetForTest()
        // G17-A1: the updater's call-gate test seam and the confirm watch (its armed session, abandoned-for-call id, listener seams and bound job).
        com.baba.callvault.system.updates.UpdateCallGate.resetForTest()
        com.baba.callvault.system.updates.UpdateConfirmWatch.forgetForTest()
        // G07-D: the idle return's lifetime delivery count and once-per-lifetime line, the idle seam of the death watch (with the registered
        // death watch it belongs to), and the exit report's once-per-process line.
        com.baba.callvault.server.IdleDeathReturn.forgetForTest()
        com.baba.callvault.server.OemCapNotice.forgetForTest()
        com.baba.callvault.server.RecorderUptime.forgetForTest()
        com.baba.callvault.server.AppStartBinderSender.resetForTest()
        com.baba.callvault.system.health.ExitReports.forgetForTest()
        // G04-E (#124): the ring window, the delayed-work hook, the one worker's flag and the said-line of "only during calls" are process-wide.
        com.baba.callvault.integrations.adb.DuringCallsWd.forgetForTest()
        com.baba.callvault.integrations.adb.RecorderRingPing.forgetForTest()
        // G06-D (#366, #367, #277): the death streak, the Shizuku no-binder streak, the last release decision, the start-up trace's watermark and
        // said-once flags, the ring's last write and the self-check's once-per-APK set are process-wide.
        com.baba.callvault.services.recording.DeathStreakLine.shared.reset()
        com.baba.callvault.services.recording.ShizukuNoBinderStreak.reset()
        com.baba.callvault.server.ShizukuBindTold.forgetForTest()
        com.baba.callvault.services.recording.RecorderLeftovers.forgetForTest()
        com.baba.callvault.data.recordings.PermanentDeleteLog.forgetForTest()
        com.baba.callvault.integrations.adb.AdbShell.lastReleaseDecisionLine = null
        com.baba.callvault.server.RecorderStartupTrace.forgetForTest()
        com.baba.callvault.server.RecorderStartupLog.forgetForTest()
        com.baba.callvault.server.LaunchSelfCheck.forgetForTest()
        // The keep-alive's stop counters: a stop sent by one test is never delivered under Robolectric, so left counted it makes a later
        // test's service start stand down at once (KeepAliveGiveUpTest failed on CI depending on test order, 2026-12-11).
        com.baba.callvault.services.recording.KeepAliveStop.resetForTest()
    }
}
