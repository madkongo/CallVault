/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.integrations.adb

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.RecorderBackend
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.services.recording.SharedStatusNotice
import com.baba.callvault.utils.SetupLog
import com.baba.callvault.utils.SetupTag
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SetupLines
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import kotlin.concurrent.withLock
import com.baba.callvault.utils.safelog.templates.AdbLines

/**
 * Enables/disables the opt-in "offline recording" (classic-tcpip loopback) transport, so the same
 * behaviour is shared by the Settings toggle and the post-update "What's new" note — one place that
 * sets the preference AND arms/disarms the loopback listener.
 *
 * The loopback port works OFF-WiFi (127.0.0.1 is always up), letting a call record with no network —
 * but arming it opens a debugging port that listens on every network the phone joins until the next reboot
 * (gated only by the phone's debugging key), which is why it is opt-in behind a warning.
 * All methods do blocking ADB I/O — call OFF the main thread.
 */
object OfflineRecording {

    private val LOG = SetupTag.OFFLINE_RECORDING

    /**
     * Turns offline recording ON: persists the opt-in and arms the loopback listener (needs Wi-Fi +
     * Wireless Debugging ONCE to arm; records off-WiFi thereafter until reboot). Re-warms the daemon so
     * the first off-WiFi call records. Returns true if the loopback listener is armed and reachable.
     */
    /**
     * Turns offline recording ON, and says how it went.
     *
     * The outcome is a [LoopbackArm] rather than a boolean so the screen can name the actual failure.
     * It used to print "connect to Wi-Fi once, then try from Settings" for every one of them.
     */
    fun enable(context: Context): LoopbackArm = transitionLock.withLock { enableLocked(context) }

    private fun enableLocked(context: Context): LoopbackArm {
        // A close that is waiting for a call is NOT cleared here: switching off and on again during one call must not lose it.
        // While the opt-in is on the policy drops it ([PendingDisarmPolicy]), and a failed enable puts the opt-in back off.
        // Arming restarts adbd, and a restart ends the call being recorded (C35). Only this button asks here;
        // the recorder launcher re-arms through AdbShell directly and is never refused.
        if (!OfflineToggleGuard.mayRestartAdbd(isRecordingLive())) {
            TransportTimeline.event(context, SafeLine.of(AdbLines.OFFLINE_NOT_SWITCHED_ON))
            SetupLog.i(LOG, SafeLine.of(SetupLines.OFFLINE_NOT_ARMING_RECORDING))
            return LoopbackArm.BUSY_RECORDING
        }
        // It cannot work without USB debugging: the listener lives inside adbd, and Android stops adbd off
        // Wi-Fi when USB debugging is off. Arming anyway would also restart adbd for nothing, which kills a
        // running Shizuku server (S1a, OP9, 2026-09-14).
        // Only a PROVEN off refuses. On a build that redacts the setting (Android 17) an unreadable
        // state used to read as off here, and off-Wi-Fi recording could never be switched on at all --
        // the user pressed the button and was told to enable something that was already enabled.
        if (AdbShell.usbDebuggingState(context).isOff) {
            SetupLog.i(LOG, SafeLine.of(SetupLines.OFFLINE_NOT_ARMING_USB_OFF))
            return LoopbackArm.NEEDS_USB_DEBUGGING
        }
        // Set BEFORE arming (arming borrows Wireless debugging only while it is on), and put back when the
        // listener did not come up, so the stored opt-in and the toggle agree (C56).
        val prefs = AppPreferences(context)
        val result = enableWithOptIn(
            wasOn = prefs.isOfflineRecordingEnabled(),
            setOptIn = { prefs.setOfflineRecordingEnabled(it) },
            arm = {
                // The user pressed the button, so Wireless debugging may be switched on for it even if they
                // had turned it off.
                AdbShell.asUserRequest { AdbShell.armLoopbackIfNeededWithReason(context) }
            },
        )
        if (result == LoopbackArm.ARMED) {
            runCatching { RecorderBackend.ensureRunning(context) }
                .onFailure { SetupLog.w(LOG, SafeLine.of(SetupLines.OFFLINE_REWARM_FAILED, Arg.failure(it))) }
        } else {
            SetupLog.i(LOG, SafeLine.of(SetupLines.OFFLINE_COULD_NOT_ARM, Arg.code(result)))
        }
        return result
    }

    /**
     * Turns offline recording OFF: clears the opt-in and closes the loopback port (best-effort).
     *
     * Returns true when nothing was left open. False means a call is being recorded AND the listener CallVault armed is
     * open: closing it restarts adbd and would end the call (C35). The close is remembered ([PendingDisarmStore]) and done when
     * the call ends and no call is up ([runPendingDisarmIfDue]), across an app restart (audit #15, UI-2). The screen says so.
     */
    fun disable(context: Context): Boolean = transitionLock.withLock { disableLocked(context) }

    private fun disableLocked(context: Context): Boolean {
        val mayDisarm = OfflineToggleGuard.mayRestartAdbd(isRecordingLive())
        val listenerOpen = !mayDisarm && AdbShell.isOwnLoopbackListenerOpen(context)
        disableInOrder(
            mayDisarm = mayDisarm,
            disarm = {
                // Under the lease, like arming: disarming needs the connection alive to send `usb:`.
                runCatching { AdbShell.asAdbUser(context, "disabling offline recording") { AdbShell.disarmLoopback(context) } }
                    .onFailure { SetupLog.w(LOG, SafeLine.of(SetupLines.OFFLINE_DISARM_FAILED, Arg.failure(it))) }
            },
            skipped = {
                // Closing the listener restarts adbd and would end the call being recorded (C35).
                TransportTimeline.event(context, SafeLine.of(AdbLines.OFFLINE_LEFT_OPEN, Arg.flag(listenerOpen)))
                SetupLog.i(LOG, SafeLine.of(SetupLines.OFFLINE_NOT_CLOSING, Arg.flag(listenerOpen)))
            },
            clearOptIn = { AppPreferences(context).setOfflineRecordingEnabled(false) },
        )
        val leftOpen = isLeftOpen(mayDisarm, listenerOpen)
        // Not forgotten: closed when the call ends, and it survives an app restart (audit #15, UI-2).
        if (leftOpen) PendingDisarmStore(context).set()
        return !leftOpen
    }

    /**
     * Audit #15: closes a listener whose disarm had to wait for a call, once no call is up. Returns what was decided.
     * A request is cleared only after the close ran without throwing, so a failure is retried at the next look.
     */
    internal fun runPendingDisarm(
        store: PendingDisarmStore, callUp: Boolean, optInOn: Boolean, listenerOpen: Boolean,
        screenOff: Boolean, msSinceCallEnded: Long?,
        disarm: (veto: () -> String?) -> Boolean, veto: () -> String?, afterClose: () -> Unit, log: (SafeLine) -> Unit,
    ): PendingDisarmPolicy.Action {
        // One at a time across the tick and the call-ended path: two closes would restart adbd twice.
        if (!pendingDisarmRunning.compareAndSet(false, true)) return PendingDisarmPolicy.Action.NONE
        try {
            val action = PendingDisarmPolicy.decide(store.isPending, callUp, optInOn, listenerOpen, screenOff, msSinceCallEnded)
            when (action) {
                PendingDisarmPolicy.Action.NONE -> Unit
                PendingDisarmPolicy.Action.DROP -> {
                    store.clear()
                    log(SafeLine.of(if (optInOn) AdbLines.OFFLINE_PD_DROPPED_ON else AdbLines.OFFLINE_PD_DROPPED_CLOSED))
                }
                PendingDisarmPolicy.Action.DISARM -> {
                    log(SafeLine.of(AdbLines.OFFLINE_PD_CLOSING))
                    val closed = runCatching { disarm(veto) }
                        .onFailure { log(SafeLine.of(AdbLines.OFFLINE_PD_FAILED, Arg.failure(it))) }
                        .getOrDefault(false)
                    if (closed) {
                        store.clear()
                        log(SafeLine.of(AdbLines.OFFLINE_PD_DONE))
                        afterClose()
                    } else {
                        log(SafeLine.of(AdbLines.OFFLINE_PD_NOT_DONE))
                    }
                }
            }
            return action
        } finally {
            pendingDisarmRunning.set(false)
        }
    }

    private val pendingDisarmRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Held by [enable] and by the pending close, so arming and closing the listener never overlap. */
    private val transitionLock = java.util.concurrent.locks.ReentrantLock()

    /** Why the listener must not be closed right now: a recorded call, a call or ring, or a recording on the local fallback. */
    private fun callBlockReason(context: Context): String? = when {
        isRecordingLive() -> "a call is being recorded"
        runCatching { com.baba.callvault.system.updates.CallInProgressGate.isCallInProgress(context) }.getOrDefault(false) -> "a call is up or ringing"
        com.baba.callvault.services.recording.LocalFallbackLease.shared.active -> "a recording is running on the local ADB fallback"
        else -> null
    }

    /**
     * Looks at the pending disarm request; blocking ADB I/O when it acts, so call off the main thread. Cheap when nothing is
     * pending. [trigger] names who asked, for the log.
     */
    fun runPendingDisarmIfDue(context: Context, trigger: DisarmTrigger) {
        val store = PendingDisarmStore(context)
        if (!store.isPending) return
        // W3-G05 §6 (G05-B, N2-015): held in Shizuku mode, before any ADB I/O or stamp.
        if (heldForShizuku(context, store)) return
        // Not while the enable path is arming; the next look tries again.
        if (!transitionLock.tryLock()) return
        try {
            val log: (SafeLine) -> Unit = { said ->
                val withTrigger = SafeLine.of(AdbLines.OFFLINE_WITH_TRIGGER, Arg.line(said), AdbWords.word(trigger.word))
                SetupLog.i(LOG, withTrigger)
                val line = said.render()
                if (!line.startsWith("pending") || line.contains("not done") || line.contains("failed") || line.contains("dropped")) {
                    runCatching { TransportTimeline.event(context, withTrigger) }
                }
            }
            // The call end is persisted (wall clock, it must survive a restart). Unknown counts as "just now": record it now and wait
            // the quiet period from here, never skip the wait because the process was restarted.
            val nowWall = System.currentTimeMillis()
            val endedAt = store.callEndedAtWallMs ?: nowWall.also { store.recordCallEnded(it) }
            val sinceEnd = (nowWall - endedAt).coerceAtLeast(0L)
            runPendingDisarm(
                store,
                callUp = callBlockReason(context) != null,
                optInOn = AppPreferences(context).isOfflineRecordingEnabled(),
                listenerOpen = AdbShell.isOwnLoopbackListenerOpen(context),
                screenOff = runCatching { context.getSystemService(android.os.PowerManager::class.java)?.isInteractive }.getOrNull() == false,
                msSinceCallEnded = sinceEnd,
                veto = { callBlockReason(context) },
                disarm = { veto -> AdbShell.asAdbUser(context, "closing the off-Wi-Fi listener after the call") { AdbShell.disarmLoopback(context, veto) } },
                afterClose = {
                    // Closing restarted adbd and the recorder went with it: ask for the ordinary relaunch, which brings it back over
                    // Wireless debugging on Wi-Fi. Off Wi-Fi the user chose not to record when they switched this off: say so.
                    if (WifiState.of(context) == WifiState.NOT_CONNECTED) {
                        log(SafeLine.of(AdbLines.OFFLINE_PD_NO_WIFI))
                    } else {
                        runCatching { RecorderBackend.ensureRunning(context) }
                            .onFailure { SetupLog.w(LOG, SafeLine.of(SetupLines.OFFLINE_RELAUNCH_FAILED, Arg.failure(it))) }
                    }
                },
                log = log,
            )
        } finally {
            transitionLock.unlock()
        }
    }

    /** [runPendingDisarmIfDue] with the trigger as text, for the callers that have not moved yet: a trigger outside the closed list reads `<other>`. */
    @LegacyAlwaysOnLine
    fun runPendingDisarmIfDue(context: Context, trigger: String) = runPendingDisarmIfDue(context, DisarmTrigger.of(trigger))

    /** [runPendingDisarmIfDue] on a thread of its own, for the keep-alive's tick and the end of a call. */
    fun runPendingDisarmAsync(context: Context, trigger: DisarmTrigger, callJustEnded: Boolean = false) {
        if (!PendingDisarmStore(context).isPending) return
        Thread { runPendingDisarmNow(context, trigger, callJustEnded) }
            .apply { isDaemon = true; name = "cv-pending-disarm" }.start()
    }

    /** [runPendingDisarmAsync] with the trigger as text, for the callers that have not moved yet. */
    @LegacyAlwaysOnLine
    fun runPendingDisarmAsync(context: Context, trigger: String, callJustEnded: Boolean = false) =
        runPendingDisarmAsync(context, DisarmTrigger.of(trigger), callJustEnded)

    /** The body of [runPendingDisarmAsync], on its worker thread. */
    internal fun runPendingDisarmNow(context: Context, trigger: DisarmTrigger, callJustEnded: Boolean) {
        // Held in Shizuku mode before the call-end stamp too (W3-G05 §6): nothing about the close is touched in that mode.
        PendingDisarmStore(context).let { if (it.isPending && heldForShizuku(context, it)) return }
        // Stamped here, on the worker thread: commit() must not run on the caller's (possibly main) thread.
        if (callJustEnded) PendingDisarmStore(context).recordCallEnded(System.currentTimeMillis())
        runCatching { runPendingDisarmIfDue(context, trigger) }
    }

    /**
     * W3-G05 §6 (G05-B, N2-015): true when a pending close must not run now because the mode is Shizuku, or unreadable (treated as
     * Shizuku). Closing the listener sends `usb:`, which restarts adbd and stops a non-root Shizuku with our recorder in it. No ADB I/O
     * here, only a property read and the store:
     * - the listener positively read as not ours (a reboot closed it): the mark is cleared, the policy's DROP, said always-on (r2 L2);
     * - otherwise the mark is KEPT and the close runs once the phone is back in built-in mode; one always-on line per process;
     * - either way the call-end time is forgotten (r2 L3): a call made in Shizuku mode is not stamped, so the next built-in look treats
     *   the end as unknown, records "now" and waits the full quiet period.
     * [savedMode] is null only on a throw: `getPrivilegedMode()` itself never throws (an unknown key reads as built-in). Called off the
     * main thread (the tick, the call-end worker).
     */
    private fun heldForShizuku(context: Context, store: PendingDisarmStore): Boolean {
        val mode = com.baba.callvault.server.savedMode(context)
        if (mode != null && !mode.needsShizuku) return false
        if (store.callEndedAtWallMs != null) store.forgetCallEnded()
        if (AdbShell.ownLoopbackListenerOpenOrUnknown(context) == false) {
            store.clear()
            val line = SafeLine.of(AdbLines.OFFLINE_PENDING_DROPPED)
            SetupLog.i(LOG, SafeLine.of(SetupLines.OFFLINE_PENDING_DROPPED))
            runCatching { TransportTimeline.event(context, line) }
            return true
        }
        if (heldLineWritten.compareAndSet(false, true)) {
            val why = AdbWords.word(if (mode == null) AdbLines.OFFLINE_WHY_UNREADABLE else AdbLines.OFFLINE_WHY_SHIZUKU)
            val line = SafeLine.of(AdbLines.OFFLINE_PENDING_HELD, why)
            SetupLog.i(LOG, SafeLine.of(if (mode == null) SetupLines.OFFLINE_PENDING_HELD_UNREADABLE else SetupLines.OFFLINE_PENDING_HELD))
            runCatching { TransportTimeline.event(context, line) }
        }
        return true
    }

    /** The held line is written once per process (§6), not on every keep-alive tick. */
    private val heldLineWritten = java.util.concurrent.atomic.AtomicBoolean(false)

    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() = heldLineWritten.set(false)

    /** UI-2: the listener stays open when the disarm was skipped for a call and a listener of ours is really open. */
    internal fun isLeftOpen(mayDisarm: Boolean, ownListenerOpen: Boolean): Boolean = !mayDisarm && ownListenerOpen

    /** The C56 ordering for enabling, free of Android so it is tested: opt-in on, arm, put back unless armed. */
    internal fun enableWithOptIn(wasOn: Boolean, setOptIn: (Boolean) -> Unit, arm: () -> LoopbackArm): LoopbackArm {
        setOptIn(true)
        val result = try {
            arm()
        } catch (e: Exception) {
            setOptIn(OfflineToggleGuard.optInAfterEnable(wasOn, LoopbackArm.NO_ADB_SERVICE))
            SetupLog.w(LOG, SafeLine.of(SetupLines.OFFLINE_ARM_THREW, Arg.failure(e)))
            throw e
        }
        setOptIn(OfflineToggleGuard.optInAfterEnable(wasOn, result))
        return result
    }

    /**
     * The C56 ordering for disabling: disarm (or skip) FIRST, and clear the opt-in whatever happens.
     * True when the disarm was attempted, false when it was skipped and the listener stays open.
     */
    internal fun disableInOrder(mayDisarm: Boolean, disarm: () -> Unit, skipped: () -> Unit, clearOptIn: () -> Unit): Boolean {
        try {
            if (mayDisarm) disarm() else skipped()
        } finally {
            clearOptIn()
        }
        return mayDisarm
    }

    /** A call is being recorded: the daemon says so, or a recording owns the shared notification (VoIP or carrier). */
    private fun isRecordingLive(): Boolean =
        runCatching { RecorderConnection.service?.isRecording == true }.getOrDefault(false) ||
            SharedStatusNotice.isHeldByRecording

    /** [runPendingDisarmNow] with the trigger as text. */
    @LegacyAlwaysOnLine
    internal fun runPendingDisarmNow(context: Context, trigger: String, callJustEnded: Boolean) =
        runPendingDisarmNow(context, DisarmTrigger.of(trigger), callJustEnded)
}

/** Who asked the pending close of the off-Wi-Fi listener to be looked at (BabApps #484 A2): a closed list, said by its words. */
enum class DisarmTrigger(val word: AdbLines) {
    KEEP_ALIVE_TICK(AdbLines.OFFLINE_TRIG_TICK),
    CALL_ENDED(AdbLines.OFFLINE_TRIG_ENDED),
    OTHER(AdbLines.OFFLINE_TRIG_OTHER),
    ;

    companion object {
        /** The trigger a caller names by text: one of the two the keep-alive uses, else [OTHER]. */
        fun of(text: String): DisarmTrigger = entries.firstOrNull { it != OTHER && it.word.text == text } ?: OTHER
    }
}
