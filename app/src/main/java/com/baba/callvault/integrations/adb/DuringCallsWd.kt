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
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.system.health.SilentFailureNotifier
import com.baba.callvault.system.updates.CallInProgressGate
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.WdLines
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/**
 * "Wireless debugging only during calls" at run time (BabApps #124, design W1-G04 §7). The decisions are in [DuringCallsWdPolicy]; this reads
 * their inputs, acts, and says every verdict in the transport timeline.
 *
 * The switch is switched on by a ring (the early check in the keep-alive), checked once per network by a probe with no call up, and
 * switched off again 30 s after the last call by [releaseIfIdle]. Between those, [idleBlocksEnable] keeps every other writer from switching it
 * on. When the app's own write is refused on this build (#407) the mode is not active at all: nothing here then touches the switch and the
 * ordinary mode behaviour applies, so a stored choice never costs calls.
 */
object DuringCallsWd {
    private const val PROBE_SETTLE_MS = 3_000L
    private const val WORK_STUCK_MS = 90_000L

    /** Elapsed time until which a ring or dial lets our own switch-on run for that call. */
    @Volatile private var armWindowUntil = 0L

    /** The last call signal; starts at the process start so a process that died during a call still releases 30 s after it restarts. */
    @Volatile private var lastActivityAt = SystemClock.elapsedRealtime()

    /** True while the trust probe's own switch-on is allowed. */
    private val probing = AtomicBoolean(false)

    /** At most one worker; a request while it runs is dropped (the next tick asks again). A worker stuck longer than [WORK_STUCK_MS] no longer blocks the next. */
    private val working = AtomicBoolean(false)
    @Volatile private var workStartedAt = 0L

    /** The keep-alive's delayed request (set by it, cleared on its teardown): posts [requestWork] after the given milliseconds. */
    @Volatile var postDelayed: ((Long) -> Unit)? = null

    /** What was last said, so a repeated verdict is one line. */
    private val lastSaid = AtomicReference<String?>(null)

    fun isActive(context: Context): Boolean = runCatching {
        val prefs = AppPreferences(context)
        prefs.isWirelessDebuggingDuringCalls() && !prefs.getPrivilegedMode().needsShizuku &&
            AdbSettingsWriter.appWriteState(context) != AppWriteState.BLOCKED
    }.getOrDefault(false)

    fun availability(context: Context): DuringCallsWdPolicy.Availability = runCatching {
        DuringCallsWdPolicy.choiceAvailability(
            builtIn = !AppPreferences(context).getPrivilegedMode().needsShizuku,
            writeState = AdbSettingsWriter.appWriteState(context),
        )
    }.getOrDefault(DuringCallsWdPolicy.Availability.Unavailable(DuringCallsWdPolicy.Reason.NOT_BUILT_IN))

    // ---- signals from the call path (memory only, no I/O) ----

    /** A ring, a dial or an off-hook: our own switch-on for this call is allowed for [DuringCallsWdPolicy.ARM_WINDOW_MS]. */
    fun onCallSignal(nowElapsed: Long = SystemClock.elapsedRealtime()) {
        armWindowUntil = nowElapsed + DuringCallsWdPolicy.ARM_WINDOW_MS
        lastActivityAt = nowElapsed
    }

    /** The call went idle: ask for the release check once the quiet time has passed. */
    fun onCallIdle(nowElapsed: Long = SystemClock.elapsedRealtime()) {
        lastActivityAt = nowElapsed
        postDelayed?.invoke(DuringCallsWdPolicy.RELEASE_IDLE_MS + 500L)
    }

    /** A Wi-Fi join: check the new network once Android has settled it. */
    fun onWifiJoined() {
        postDelayed?.invoke(PROBE_SETTLE_MS)
    }

    // ---- the enable gate ----

    /**
     * Whether the mode keeps every writer from switching Wireless debugging on now. Between calls nothing may. While a ring, a dial or a call
     * asks for it, only a network that already allowed Wireless debugging may (prevention: a call never meets Android's prompt); the trust
     * probe's own write is always allowed. [trust] reads the current network, replaceable in tests.
     */
    fun idleBlocksEnable(
        context: Context,
        nowElapsed: Long = SystemClock.elapsedRealtime(),
        trust: () -> DuringCallsWdPolicy.Trust = { DuringCallsTrustStore(context).trustOf(DuringCallsTrustStore.hashOfCurrent(context)) },
    ): Boolean {
        if (!isActive(context)) return false
        if (probing.get()) return false
        val asked = nowElapsed < armWindowUntil || callUp(context)
        if (!asked) return true
        return trust() != DuringCallsWdPolicy.Trust.TRUSTED
    }

    /** Whether a call is up; an unreadable state reads as up, so nothing is switched on or off against a call we cannot see. */
    private fun callUp(context: Context): Boolean = runCatching { CallInProgressGate.isCallInProgress(context) }.getOrDefault(true)

    // ---- the keep-alive's relaunch ----

    fun relaunchVerdict(context: Context): DuringCallsWdPolicy.Relaunch = DuringCallsWdPolicy.relaunch(
        modeActive = isActive(context),
        callUp = runCatching { CallInProgressGate.isCallInProgress(context) }.getOrNull(),
    )

    // ---- the ring ----

    /** Why this ring must not arm, or null. Off the main thread: it reads the switch. Says the verdict and, for Wi-Fi and network causes, tells the user. */
    fun armBlockNow(context: Context): DuringCallsWdPolicy.ArmBlock? {
        val store = DuringCallsTrustStore(context)
        val block = DuringCallsWdPolicy.armBlock(
            DuringCallsWdPolicy.ArmInputs(
                modeActive = isActive(context),
                wish = runCatching { WdLedger.of(context).wish }.getOrDefault(UserWdWish.ASKING),
                autoBlocked = AutoBlocker.cachedVerdict().blocking,
                writeState = AdbSettingsWriter.appWriteState(context),
                wifi = WifiState.of(context),
                trust = store.trustOf(DuringCallsTrustStore.hashOfCurrent(context)),
                wdNow = runCatching { WirelessDebuggingReading.state(context) }.getOrDefault(WdState.UNKNOWN),
            ),
        )
        if (block == null) say(context, "go", SafeLine.of(WdLines.DC_ARM_GO)) else say(context, "block-$block", SafeLine.of(WdLines.DC_ARM_BLOCKED, Arg.code(block)))
        return block
    }

    /** True when the ring must not go on to arm: said, and the user told where the cause is theirs to fix. */
    fun vetoRing(context: Context): Boolean {
        // A recorder that is already up (a second call within the quiet time, USB debugging holding adbd) needs no arming and no notice.
        if (RecorderConnection.isConnected) return false
        val block = armBlockNow(context) ?: return false
        if (block == DuringCallsWdPolicy.ArmBlock.NOT_THIS_MODE) return false
        val tell = when (block) {
            DuringCallsWdPolicy.ArmBlock.NO_WIFI, DuringCallsWdPolicy.ArmBlock.WIFI_UNKNOWN -> false
            DuringCallsWdPolicy.ArmBlock.NETWORK_REFUSED, DuringCallsWdPolicy.ArmBlock.NETWORK_NOT_PROBED -> true
            else -> null
        }
        if (tell != null) runCatching { SilentFailureNotifier.noteDuringCallsNotRecorded(context, needsNetworkAllowed = tell) }
            .onFailure { say(context, "notice-failed", SafeLine.of(WdLines.DC_NOTICE_FAILED, Arg.cls(it))) }
        return true
    }

    // ---- the worker: network check and release ----

    /** Starts the one worker (a tick, a join, a chosen mode, a call end) on the process scope. Never blocks the caller. */
    fun requestWork(context: Context) {
        val app = context.applicationContext
        if (!isActive(app)) return
        val now = SystemClock.elapsedRealtime()
        if (working.get() && now - workStartedAt > WORK_STUCK_MS) working.set(false)
        if (!working.compareAndSet(false, true)) return
        workStartedAt = now
        // The process scope on IO (threading policy: no new raw thread); the settle and the read-back wait with delay(), never a blocked thread.
        com.baba.callvault.ProcessScope.scope.launch(Dispatchers.IO) {
            try {
                probeIfDue(app)
                releaseIfIdle(app)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                say(app, "work-failed", SafeLine.of(WdLines.DC_WORK_FAILED, Arg.cls(e)))
            } finally {
                working.set(false)
            }
        }
    }

    /** The trust probe's inputs, read now and judged by the policy; a plain function (no suspension), so each read can fail safely. */
    private fun probeSkipNow(context: Context, store: DuringCallsTrustStore, hash: String?, nowWall: Long): DuringCallsWdPolicy.ProbeSkip? =
        DuringCallsWdPolicy.probeSkip(
            modeActive = isActive(context),
            callUp = runCatching { CallInProgressGate.isCallInProgress(context) }.getOrNull(),
            wifi = WifiState.of(context),
            trust = store.trustOf(hash),
            wdNow = runCatching { WirelessDebuggingReading.state(context) }.getOrDefault(WdState.UNKNOWN),
            wish = runCatching { WdLedger.of(context).wish }.getOrDefault(UserWdWish.ASKING),
            autoBlocked = AutoBlocker.cachedVerdict().blocking,
            writeState = AdbSettingsWriter.appWriteState(context),
            refusedReprobeDue = store.refusedReprobeDue(hash, nowWall),
        )

    /** The refused network's notice; the failure of the post is said, never thrown. */
    private fun tellNetworkRefused(context: Context) {
        runCatching { SilentFailureNotifier.noteDuringCallsNotRecorded(context, needsNetworkAllowed = true) }
            .onFailure { say(context, "notice-failed", SafeLine.of(WdLines.DC_NOTICE_FAILED, Arg.cls(it))) }
    }

    private suspend fun probeIfDue(context: Context) {
        val store = DuringCallsTrustStore(context)
        val hash = DuringCallsTrustStore.hashOfCurrent(context)
        val nowWall = System.currentTimeMillis()
        val skip = probeSkipNow(context, store, hash, nowWall)
        if (skip != null) {
            if (skip != DuringCallsWdPolicy.ProbeSkip.NOT_THIS_MODE) say(context, "probe-skip-$skip", SafeLine.of(WdLines.DC_PROBE_SKIPPED, Arg.code(skip)))
            return
        }
        if (hash == null) {
            say(context, "probe-unreadable", SafeLine.of(WdLines.DC_PROBE_NETWORK_UNREADABLE))
            return
        }
        probing.set(true)
        try {
            val written = AdbShell.enableWirelessDebugging(context)
            if (!written) {
                say(context, "probe-not-written", SafeLine.of(WdLines.DC_PROBE_NOT_WRITTEN))
                return
            }
            delay(DuringCallsWdPolicy.PROBE_READBACK_MS)
            val verdict = DuringCallsWdPolicy.probeVerdict(readBackNow(context))
            say(context, "probe-$verdict", SafeLine.of(WdLines.DC_PROBE_VERDICT, Arg.code(verdict)))
            when (verdict) {
                DuringCallsWdPolicy.ProbeVerdict.TRUSTED -> store.markTrusted(hash)
                DuringCallsWdPolicy.ProbeVerdict.REFUSED -> {
                    store.markRefused(hash, nowWall)
                    tellNetworkRefused(context)
                }
                DuringCallsWdPolicy.ProbeVerdict.UNKNOWN -> Unit
            }
        } finally {
            probing.set(false)
        }
        // Ours and idle: the probe's on is switched off at once (the owner check and the call veto are the release's own).
        AdbShell.releaseWirelessDebugging(context, "network check", endOfCallInDuringCallsMode = true)
    }

    private fun readBackNow(context: Context): WdState = runCatching { WirelessDebuggingReading.state(context) }.getOrDefault(WdState.UNKNOWN)

    private fun releaseIfIdle(context: Context) {
        val now = SystemClock.elapsedRealtime()
        val ownOn = runCatching { WdLedger.of(context).mayReleaseOwnOn }.getOrDefault(false) &&
            runCatching { WirelessDebuggingReading.state(context) == WdState.ON }.getOrDefault(false)
        val hold = DuringCallsWdPolicy.releaseHold(
            modeActive = isActive(context),
            waiting = ownOn,
            callUp = runCatching { CallInProgressGate.isCallInProgress(context) }.getOrNull(),
            recorderRecording = recorderRecording(),
            idleMs = now - lastActivityAt,
        )
        if (hold != null) {
            if (hold != DuringCallsWdPolicy.ReleaseHold.NOT_THIS_MODE && hold != DuringCallsWdPolicy.ReleaseHold.NOT_WAITING) {
                say(context, "hold-$hold", SafeLine.of(WdLines.DC_RELEASE_HELD, Arg.code(hold)))
            }
            return
        }
        AdbShell.releaseWirelessDebugging(context, "call ended", endOfCallInDuringCallsMode = true)
        say(context, "released", SafeLine.of(WdLines.DC_RELEASED))
    }

    /** Whether the live recorder is recording; null when it cannot say (a failed binder call), no recorder meaning not recording. */
    private fun recorderRecording(): Boolean? {
        val service = RecorderConnection.service ?: return false
        return runCatching { service.isRecording }.getOrNull()
    }

    private fun say(context: Context, key: String, line: SafeLine) {
        if (lastSaid.getAndSet(key) == key) return
        runCatching { TransportTimeline.event(context, line) }
    }

    internal fun forgetForTest() {
        armWindowUntil = 0L
        lastActivityAt = SystemClock.elapsedRealtime()
        probing.set(false)
        working.set(false)
        workStartedAt = 0L
        postDelayed = null
        lastSaid.set(null)
    }
}
