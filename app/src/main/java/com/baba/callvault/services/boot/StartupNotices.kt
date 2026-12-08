/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import com.baba.callvault.ProcessScope
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.WdAsk
import com.baba.callvault.integrations.adb.WdState
import com.baba.callvault.integrations.adb.WirelessDebuggingReading
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.boot.StartupWindowPolicy.Close
import com.baba.callvault.services.boot.StartupWindowPolicy.EndNotice
import com.baba.callvault.services.boot.StartupWindowPolicy.Held
import com.baba.callvault.services.recording.DaemonKeepAliveService
import com.baba.callvault.services.recording.DownSource
import com.baba.callvault.services.recording.ReadinessNotice
import com.baba.callvault.services.recording.ReadinessNoticeText
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.launch

/**
 * BabApps #538 (design 2026-12-08-design-boot-notices.md sections 4.3 and 4.4): what ends a start-up window and what the user is told.
 *
 * - [onRecorderReady] is the ONE ready step. Every place that knows the recorder is up calls it: it closes the window (READY), takes down
 *   "can't record" 4716, 4742 and (when the keep-alive runs) 4741, says any of them it still found standing as a quirk, and logs the time to ready.
 *   So no "can't record" notice stands next to a 4720 that reads Ready.
 * - [judge] ends a window that ran out (or was forced by a call's failed bring-up): the cause is read FRESH and exactly ONE notice for it is posted.
 *
 * Both run off the main thread (a notification read, a cause read, a post).
 */
object StartupNotices {
    /** Where the ready step was called from, for its always-on line. */
    enum class ReadySource { KEEP_ALIVE, KEEP_ALIVE_REPOST, BOOT_SERVICE, APP_START, MODE_SWITCH, SHIZUKU_BOUND, BRING_UP_RUN, JUDGE, END_RECHECK }

    /** The "can't record" notices the ready step takes down. */
    enum class CantRecord { RECORDER_DOWN_4716, LOCKED_BOOT_4742, KEEP_ALIVE_DOWN_4741 }

    /** At most one read of the notices on screen this often outside a window's own close: the ready step runs on every keep-alive tick. */
    internal const val SWEEP_EVERY_MS = 60_000L

    @Volatile private var lastSweepAt = Long.MIN_VALUE
    @Volatile private var keepAliveKeptSaid = false
    private val judging = AtomicBoolean(false)

    /** One judgement at a time (the tick, the backup alarm and a restarted process can meet): a second one finds the window closed, so the notice goes out once. */
    private val judgeLock = Any()

    /** How off-main work is started: the process scope in production; a test runs it inline. */
    @Volatile internal var launcher: (() -> Unit) -> Unit = { work -> ProcessScope.scope.launch { work() } }

    /** Whether the keep-alive service runs (the only time 4741 is false). A seam for tests. */
    @Volatile internal var keepAliveRunning: () -> Boolean = { DaemonKeepAliveService.isRunning }

    /** What Wireless debugging reads now (blocking: off main). A seam for tests. */
    @Volatile internal var wdState: (Context) -> WdState = { c -> WirelessDebuggingReading.state(c) }

    // ---- the ready step ----

    fun onRecorderReady(context: Context, source: ReadySource) {
        val app = context.applicationContext
        val closed = runCatching { StartupWindow.close(app, Close.READY) }.getOrNull()
        if (closed != null) {
            StartupWindow.say(app, SafeLine.of(SystemLines.SW_READY_AFTER, Arg.seconds((StartupWindow.elapsedNow() - closed.openedAtElapsedMs).coerceAtLeast(0L) / 1000), Arg.count(closed.failedRuns), Arg.code(source)))
            closed.held.forEach { StartupWindow.say(app, SafeLine.of(SystemLines.SW_HELD_DROPPED, Arg.code(it), Arg.code(Close.READY))) }
            // What this window's own end may have posted before the recorder connected: a lost pairing (4719) and a "check Wireless debugging" (4739) are moot now.
            runCatching { SilentFailureNotifier.clearPairingLost(app) }
            if (Held.WD_CHECK in closed.held) runCatching { SilentFailureNotifier.clearWirelessDebuggingSwitchOnRequest(app) }
        }
        val now = SystemClock.elapsedRealtime()
        val sweep = closed != null || lastSweepAt == Long.MIN_VALUE || now - lastSweepAt >= SWEEP_EVERY_MS
        // Read BEFORE the cancels: what is still up next to Ready is a quirk worth a line.
        val standing = if (sweep) { lastSweepAt = now; standingNow(app) } else emptySet()
        val keepAliveUp = keepAliveRunning()
        runCatching { SilentFailureNotifier.clearRecorderUnavailable(app) }
        runCatching { LockedBootNotice.cancel(app) }
        // 4741 says the keep-alive service is down. It is false only while that service runs; a recorder that is up for another reason (a call's bring-up, the
        // app start) does not make it false, and taking it down then would hide a real problem (design section 4.3 says cancel; the code's fact decides).
        if (keepAliveUp) runCatching { SilentFailureNotifier.clearKeepAliveDown(app) }
        else if (CantRecord.KEEP_ALIVE_DOWN_4741 in standing && !keepAliveKeptSaid) {
            keepAliveKeptSaid = true
            StartupWindow.say(app, SafeLine.of(SystemLines.SW_KEEPALIVE_DOWN_KEPT))
        }
        standing.forEach { found ->
            when {
                found == CantRecord.LOCKED_BOOT_4742 -> StartupWindow.say(app, SafeLine.of(SystemLines.SW_LOCKED_NOTICE_FOUND_AFTER_UNLOCK))
                found == CantRecord.KEEP_ALIVE_DOWN_4741 && !keepAliveUp -> Unit
                else -> StartupWindow.say(app, SafeLine.of(SystemLines.SW_CLEARED_AT_READY, Arg.code(found)))
            }
        }
        if (sweep) runCatching { BootUnlockGap.sayLateLockedBootOutcome(app, StartupWindow.wallNow() - StartupWindow.elapsedNow()) }
    }

    /** The "can't record" notices on screen now; empty when none. An unreadable list says so and returns empty (the ids are cancelled blind). */
    private fun standingNow(app: Context): Set<CantRecord> = try {
        val ids = app.getSystemService(NotificationManager::class.java).activeNotifications.map { it.id }.toSet()
        buildSet {
            if (SilentFailureNotifier.ID_RECORDER_UNAVAILABLE in ids) add(CantRecord.RECORDER_DOWN_4716)
            if (LockedBootNotice.ID in ids) add(CantRecord.LOCKED_BOOT_4742)
            if (SilentFailureNotifier.ID_KEEPALIVE_DOWN in ids) add(CantRecord.KEEP_ALIVE_DOWN_4741)
        }
    } catch (e: Exception) {
        StartupWindow.say(app, SafeLine.of(SystemLines.SW_READY_SWEEP_UNREAD, Arg.failure(e)))
        emptySet()
    }

    // ---- what [SilentFailureNotifier.warnRecorderDownNow] asks ----

    /**
     * The gate of a recorder-down alert: the start-up window holds what start-up resolves by itself (Wi-Fi still joining, Shizuku starting, the first bind).
     * A Shizuku death is an event, not a slow start, and the window's own end is the one notice it owes: neither is held.
     */
    internal fun downGate(context: Context, source: DownSource, cause: ReadinessNotice?): StartupWindow.Gate =
        if (source == DownSource.STARTUP_END || source == DownSource.SHIZUKU_DIED) StartupWindow.Gate.POST
        else StartupWindow.gate(context, Held.RECORDER_DOWN, cause, source.name)

    /** What decides before a 4716 is posted: held (false, nothing posted), or a lost pairing told as its own 4719 (design section 4.4: one notice for one cause); null posts the 4716. */
    internal fun beforeDownPost(context: Context, gate: StartupWindow.Gate, cause: ReadinessNotice?): Boolean? = when {
        gate.held -> false
        cause == ReadinessNotice.PAIRING_LOST -> tellPairingLost(context, gate)
        else -> null
    }

    private fun tellPairingLost(context: Context, gate: StartupWindow.Gate): Boolean {
        val told = SilentFailureNotifier.warnPairingLost(context)
        // Only reached with no window open (a held cause returns earlier), so the line says so: a reader must not infer a window ran.
        StartupWindow.say(context, SafeLine.of(SystemLines.SW_NOTICE_NO_WINDOW, Arg.code(EndNotice.PAIRING_LOST_4719), Arg.code(ReadinessNotice.PAIRING_LOST), Arg.flag(told)))
        closeAfterPost(context, gate, told)
        return told
    }

    /** A cause start-up cannot fix: the window ends once its notice is out (never before: closed but nobody told). */
    internal fun closeAfterPost(context: Context, gate: StartupWindow.Gate, posted: Boolean) {
        if (posted) gate.closeAfterPost?.let { StartupWindow.close(context, it) }
    }

    // ---- runs (called after every RecorderBackend.ensureRunning) ----

    /**
     * One bring-up run ended. Free when no window is open. Up: the ready step. Down in a call's own bring-up: the window ends now and the cause is told
     * during the call (the ring itself is no evidence: the call's bring-up may well succeed). Down otherwise: one more failed run, but only for the caller
     * that LED the run ([ledRun]): callers that joined it share its one result, which is one failure, not one each (GP M1).
     */
    fun onRunEnded(context: Context, up: Boolean, isCall: Boolean, ledRun: Boolean) {
        val app = context.applicationContext
        if (StartupWindow.currentOpen(app) == null) return
        when {
            up -> launcher { runCatching { onRecorderReady(app, ReadySource.BRING_UP_RUN) } }
            isCall -> launcher { runCatching { judge(app, Close.CALL_BRINGUP_FAILED) } }
            ledRun -> StartupWindow.noteFailedRun(app)
        }
    }

    // ---- judging ----

    /** Asks for a judgement off the caller's thread, one at a time. */
    fun requestJudge(context: Context) {
        if (!judging.compareAndSet(false, true)) return
        val app = context.applicationContext
        launcher { try { runCatching { judge(app) } } finally { judging.set(false) } }
    }

    /**
     * Ends a window that is due, or that [forced] ends now. Blocking: off the main thread. Returns nothing: a window that is not due stays open.
     * Called by the keep-alive tick, the backup alarm and a restarted process (a process killed mid-start still tells).
     */
    fun judge(context: Context, forced: Close? = null) {
        val app = context.applicationContext
        synchronized(judgeLock) {
            val snap = StartupWindow.currentOpen(app) ?: return
            try {
                if (RecorderConnection.isConnected) return onRecorderReady(app, ReadySource.JUDGE)
                val cause = runCatching { ReadinessNoticeText.current(app, ready = false) }.getOrNull()
                val switchedOff = AppPreferences(app).getRecordingState() == RecordingState.STOPPED || cause in ReadinessNotice.DURING_CALLS_IDLE
                if (switchedOff) return dropped(app, StartupWindow.close(app, Close.SWITCHED_OFF), Close.SWITCHED_OFF, nothingPosted = true)
                val due = forced ?: StartupWindowPolicy.dueClose(StartupWindow.elapsedNow() - snap.openedAtElapsedMs, snap.failedRuns) ?: return
                tell(app, snap, due, cause)
            } catch (e: Exception) {
                // The window stays open and is judged again at the next tick: a notice that could not be posted is never marked as told.
                StartupWindow.say(app, SafeLine.of(SystemLines.SW_JUDGE_FAILED, Arg.failure(e)))
            }
        }
    }

    /** A notice that cannot be posted is tried again at every judgement for this long; then the window ends without one (a post that never works must not loop for ever). */
    internal const val GIVE_UP_AFTER_MS = 2 * StartupWindowPolicy.HARD_CAP_MS

    /**
     * Posts the ONE notice for [cause], then (only if it really went out) closes the window. A notice that was not posted (the re-read inside it found the cause gone,
     * or the post failed) leaves the window open for the next judgement: closed and nobody told is the one outcome never allowed.
     */
    private fun tell(app: Context, snap: StartupWindow.Snapshot, why: Close, cause: ReadinessNotice?) {
        val wdCheckHeld = Held.WD_CHECK in snap.held
        val wd = if (wdCheckHeld) wdState(app) else null
        val end = StartupWindowPolicy.endNotice(cause, wdCheckHeld, wdProvenOff = wd == WdState.OFF, wdUnreadable = wd == WdState.UNKNOWN || wd == WdState.NO_INFO)
        val posted = when (end) {
            EndNotice.PAIRING_LOST_4719 -> SilentFailureNotifier.warnPairingLost(app)
            EndNotice.WD_SWITCH_ON_4739 -> SilentFailureNotifier.askToSwitchWirelessDebuggingOn(app, WdAsk.SWITCH_ON)
            EndNotice.WD_CHECK_4739 -> SilentFailureNotifier.askToSwitchWirelessDebuggingOn(app, WdAsk.CHECK)
            EndNotice.RECORDER_DOWN_4716 -> SilentFailureNotifier.warnRecorderDownNow(app, DownSource.STARTUP_END)
        }
        val shownCause: Enum<*> = cause ?: Unreadable.UNREADABLE
        // A late binder may have connected while the notice went out: then it is false, and the ready step takes it (and what it just posted) down.
        if (RecorderConnection.isConnected) {
            StartupWindow.say(app, SafeLine.of(SystemLines.SW_NOTICE, Arg.code(end), Arg.code(shownCause), Arg.flag(posted)))
            onRecorderReady(app, ReadySource.END_RECHECK)
            return cancelPosted(app, end)
        }
        if (!posted) return notPosted(app, snap, why, end, shownCause)
        StartupWindow.say(app, SafeLine.of(SystemLines.SW_NOTICE, Arg.code(end), Arg.code(shownCause), Arg.flag(true)))
        dropped(app, StartupWindow.close(app, why), why, nothingPosted = false, kept = end)
    }

    private fun notPosted(app: Context, snap: StartupWindow.Snapshot, why: Close, end: EndNotice, shownCause: Enum<*>) {
        val age = StartupWindow.elapsedNow() - snap.openedAtElapsedMs
        if (age < GIVE_UP_AFTER_MS) {
            StartupWindow.say(app, SafeLine.of(SystemLines.SW_NOTICE_NOT_POSTED, Arg.code(end), Arg.code(shownCause), Arg.seconds(age / 1000)))
            return
        }
        StartupWindow.say(app, SafeLine.of(SystemLines.SW_GAVE_UP, Arg.code(end), Arg.code(shownCause), Arg.seconds(age / 1000)))
        dropped(app, StartupWindow.close(app, why), why, nothingPosted = true)
    }

    /** What the window's own end posted, taken down because the recorder connected meanwhile (4716 is the ready step's own). */
    private fun cancelPosted(app: Context, end: EndNotice) {
        when (end) {
            EndNotice.PAIRING_LOST_4719 -> runCatching { SilentFailureNotifier.clearPairingLost(app) }
            EndNotice.WD_SWITCH_ON_4739, EndNotice.WD_CHECK_4739 -> runCatching { SilentFailureNotifier.clearWirelessDebuggingSwitchOnRequest(app) }
            EndNotice.RECORDER_DOWN_4716 -> Unit
        }
    }

    private enum class Unreadable { UNREADABLE }

    private fun dropped(app: Context, closed: StartupWindow.Snapshot?, why: Close, nothingPosted: Boolean, kept: EndNotice? = null) {
        closed?.held?.filter { nothingPosted || !coveredBy(it, kept) }?.forEach { StartupWindow.say(app, SafeLine.of(SystemLines.SW_HELD_DROPPED, Arg.code(it), Arg.code(why))) }
    }

    /** The held kind the one posted notice stands for (4716 for the down alert, 4719 for the pairing, 4739 for the switch). */
    private fun coveredBy(held: Held, end: EndNotice?): Boolean = when (end) {
        EndNotice.RECORDER_DOWN_4716 -> held == Held.RECORDER_DOWN
        EndNotice.PAIRING_LOST_4719 -> held == Held.PAIRING_LOST
        EndNotice.WD_SWITCH_ON_4739, EndNotice.WD_CHECK_4739 -> held == Held.WD_CHECK
        null -> false
    }

    internal fun resetForTest() {
        lastSweepAt = Long.MIN_VALUE
        keepAliveKeptSaid = false
        judging.set(false)
        launcher = { work -> ProcessScope.scope.launch { work() } }
        wdState = { c -> WirelessDebuggingReading.state(c) }
        keepAliveRunning = { DaemonKeepAliveService.isRunning }
    }
}
