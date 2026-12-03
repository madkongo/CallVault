/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.os.SystemClock
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.KeepAliveLines

/** Events after which adbd is looked at at once instead of at the next keep-alive tick (audit #4). */
enum class AdbdEarlyCheckTrigger(val label: String) {
    SCREEN_ON("screen on"),
    WIFI_JOINED("Wi-Fi joined"),
    USB_STATE_CHANGED("USB state changed"),
    RECORDER_DIED("recorder died"),

    /** A call is ringing (design W1-G04 §2.4, #411): looked at at once, past the [AdbdEarlyCheckPolicy.MIN_GAP_MS] gate, because a call is coming. */
    RINGING("ringing"),
}

/**
 * Event-driven early looks at adbd (audit #4, a17transport). A stopped adbd with both switches reading on can stay stopped
 * for hours (GH #89); recovery used to wait for the minute tick to accumulate two sightings, so a call starting meanwhile
 * was lost. Each event below asks for a look now, and a first stopped sighting is confirmed [CONFIRM_DELAY_MS] later so the
 * revival can act within seconds, not minutes. The back-off, the call veto and the connected-recorder veto in the revival
 * itself still decide whether a cycle may run; nothing here cycles anything.
 */
object AdbdEarlyCheckPolicy {
    /** Longer than [AdbdRevivalPolicy.STUCK_AFTER_MS] so the confirming look sees a stop that is already "stuck". */
    const val CONFIRM_DELAY_MS = 11_000L

    /** Events closer together than this are one check (a screen-on, a USB state change and a Wi-Fi join often arrive together). */
    const val MIN_GAP_MS = 15_000L

    fun shouldRun(usesAdb: Boolean, recordingSwitchedOff: Boolean, recorderAlive: Boolean): Boolean =
        usesAdb && !recordingSwitchedOff && !recorderAlive

    /** A ring bypasses the gate: the screen-on of that very ring would otherwise swallow it for 15 s (§2.4). */
    fun bypassesGate(trigger: AdbdEarlyCheckTrigger): Boolean = trigger == AdbdEarlyCheckTrigger.RINGING

    /**
     * #411 (design §2.4): at SCREEN_ON and RINGING a recorder that does not answer the ping is relaunched at once (the keep-alive's own
     * relaunch), not at the next tick. Other triggers keep their own relaunch paths.
     */
    fun relaunchesAtOnce(trigger: AdbdEarlyCheckTrigger): Boolean =
        trigger == AdbdEarlyCheckTrigger.SCREEN_ON || trigger == AdbdEarlyCheckTrigger.RINGING

    /** How the early look relaunches a recorder that did not answer (round 2, M3). */
    enum class Relaunch { NONE, NORMAL, FORCED }

    /**
     * Only a ping that proves the recorder gone ([RecorderReach.Ping.NO_BINDER], [RecorderReach.Ping.DEAD]) relaunches; a timeout, a hung earlier
     * ping or a throw is only logged (the recorder may be slow but alive). At RINGING the relaunch is forced (a call is coming); at SCREEN_ON it
     * keeps the keep-alive's throttle, the open-port failure cap and the back-off (at most once per back-off window).
     */
    fun relaunchFor(trigger: AdbdEarlyCheckTrigger, ping: RecorderReach.Ping, confirming: Boolean, recordingOff: Boolean): Relaunch = when {
        confirming || recordingOff || !relaunchesAtOnce(trigger) -> Relaunch.NONE
        ping != RecorderReach.Ping.NO_BINDER && ping != RecorderReach.Ping.DEAD -> Relaunch.NONE
        trigger == AdbdEarlyCheckTrigger.RINGING -> Relaunch.FORCED
        else -> Relaunch.NORMAL
    }

    /** Ring callbacks closer than this are one ring (a ring is delivered more than once): one early check, one thread. */
    const val RING_GAP_MS = 3_000L

    /** After the first look: another one is worth scheduling only while adbd reads stopped and has not yet been seen twice. */
    fun needsConfirmingLook(state: AdbdState, streak: AdbdStoppedStreak): Boolean =
        state == AdbdState.STOPPED && streak.checks < 2

    /** Item 1: switching Wireless debugging ON is never part of an early check while a refusal stands on this network. */
    fun mayEnableWirelessDebugging(usesAdb: Boolean, refusalStands: Boolean): Boolean = usesAdb && !refusalStands

    /** Spaces early checks by [MIN_GAP_MS]. Thread-safe. */
    class Gate(private val minGapMs: Long = MIN_GAP_MS) {
        private var lastAdmittedMs = -1L

        @Synchronized
        fun admit(nowMs: Long): Boolean {
            if (lastAdmittedMs >= 0 && nowMs - lastAdmittedMs < minGapMs) return false
            lastAdmittedMs = nowMs
            return true
        }
    }
}

/**
 * The ring's way into the keep-alive (design W1-G04 §2.4): [com.baba.callvault.services.call.CallSessionManager] calls [onRinging] on a RINGING;
 * the live keep-alive service sets [handler] in onCreate and clears it in onDestroy. No I/O here (it runs on the caller's thread, the main
 * looper): the handler only starts the keep-alive's bounded early check. With no keep-alive running there is nothing to do, and it is said.
 */
object RecorderRingPing {
    @Volatile var handler: (() -> Unit)? = null

    /** True when a live keep-alive took the ring. */
    fun onRinging(): Boolean {
        val h = handler ?: return false
        h()
        return true
    }

    /**
     * G04-E (#124, design §7.2): in "only during calls" the recorder is down between calls, so EVERY call needs the same arming a carrier ring
     * gets: an outgoing dial, an off-hook with no ring, an app call's first sign. Other modes keep their ring-only early check (nothing changes
     * for them), so [ringing] false does nothing there. With no live keep-alive nothing can arm before the call-start bring-up, and that is said
     * in the always-on log (the user's first seconds, or the whole call, may be lost). No I/O beyond one log line.
     */
    fun onCallSignal(context: Context, ringing: Boolean, nowElapsed: Long = SystemClock.elapsedRealtime()): Boolean {
        // G04-D2 §2.3: a ring (carrier or app call) is a trigger of the sideload hand-over. One `execute`, and only while a stale handle is kept.
        com.baba.callvault.server.SideloadHandoverWiring.post(context)
        val active = DuringCallsWd.isActive(context)
        if (!ringing && !active) return false
        // One call gives several signals (a ring, the answer, the app's own): the later ones do not ask again. A ring always asks (its own 3 s gate dedupes).
        if (!ringing && active && nowElapsed - lastArmSignalAt in 0 until SAME_CALL_MS) return true
        val took = onRinging()
        if (took && active) lastArmSignalAt = nowElapsed
        if (!took && active) CallEndLog.record(context, SafeLine.of(KeepAliveLines.TL_CALL_NO_KEEPALIVE))
        return took
    }

    /** A call ended (phone or app): its signals are over, so the next call's first sign asks again however soon it comes. */
    fun onCallIdle() { lastArmSignalAt = -SAME_CALL_MS }

    /** The keep-alive did not start the check an accepted signal asked for (stand-down, gate, destroyed): the memory of it goes, the next sign asks again. */
    fun notStarted() { lastArmSignalAt = -SAME_CALL_MS }

    /** Signals this close together are one call's: the second does not ask the keep-alive again. */
    const val SAME_CALL_MS = 30_000L

    /** When the keep-alive last took a signal in "only during calls"; reset by [forgetForTest]. */
    @Volatile private var lastArmSignalAt = -SAME_CALL_MS

    internal fun forgetForTest() {
        handler = null
        lastArmSignalAt = -SAME_CALL_MS
    }
}
