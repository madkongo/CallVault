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

    /** The trust of the network the phone is on, as the worker last read it; null when not known. Read by the status line, which may not do I/O. */
    @Volatile private var cachedTrust: DuringCallsWdPolicy.Trust? = null

    /** True when the phone is on Wi-Fi whose identity the worker could not read: such a network is never judged, so it is neither "checking" nor ready. */
    @Volatile private var unreadableNetwork = false

    /** The keep-alive's notice refresh (set by it, cleared on its teardown); asked when the worker changes what the status line says. */
    @Volatile var onStatusChanged: (() -> Unit)? = null

    /** The keep-alive's delayed request (set by it, cleared on its teardown): posts [requestWork] after the given milliseconds. */
    @Volatile var postDelayed: ((Long) -> Unit)? = null

    /** Counts call signals, so a pairing refresh can tell that a ring, a dial or an off-hook came since it began (memory only). */
    private val signalSeq = java.util.concurrent.atomic.AtomicLong(0L)

    /** The alarm's wakelock, waiting for the worker to take the run it was acquired for. */
    private val alarmWake = AtomicReference<PairingWake?>(null)

    /** The value to remember at the start of a run; [signalSince] tells whether a call signal came after it. */
    fun signalToken(): Long = signalSeq.get()

    fun signalSince(token: Long): Boolean = signalSeq.get() != token

    /**
     * Lets the pairing refresh's own Wireless-debugging write through the mode's idle block, as the trust probe's is. Restores what it found on every
     * exit. The refresh asks it only after its own rules passed (trusted Wi-Fi, no call, the enable gate), and the writer's call veto is untouched.
     */
    internal fun <T> whileOwnEnableAllowed(block: () -> T): T {
        val before = probing.getAndSet(true)
        try {
            return block()
        } finally {
            probing.set(before)
        }
    }

    internal fun ownEnableAllowedNow(): Boolean = probing.get()

    /** Keeps [wake] for the next worker pass; a wakelock already waiting is released (the newer alarm covers the same work). */
    internal fun stageAlarmWake(wake: PairingWake?) {
        alarmWake.getAndSet(wake)?.release()
    }

    /** What the pairing alarm does when it fires (round 4): the refresh, or only the close of a leftover listener when the mode is not ours any more. */
    internal enum class AlarmRoute { REFRESH, CLOSE_ONLY }

    internal fun alarmRoute(modeActive: Boolean): AlarmRoute = if (modeActive) AlarmRoute.REFRESH else AlarmRoute.CLOSE_ONLY

    /** The alarm fired: the worker runs the alarm refresh on its next pass. False (and the wakelock released) when the mode is not active. */
    internal fun requestAlarmWork(context: Context, wake: PairingWake?): Boolean {
        if (alarmRoute(isActive(context)) == AlarmRoute.CLOSE_ONLY) {
            // Round 4: the alarm is the marker's too. A mode left since the hop must not drop the close retry; nothing else runs.
            requestPairingClose(context, PairingRefreshRunner.CloseTrigger.PASS, wake)
            return false
        }
        stageAlarmWake(wake)
        requestWork(context)
        return true
    }

    /**
     * A network change or loss, or the process start: a listener the refresh left open is closed now, not at the next trusted join (round 2, security
     * HIGH). Never blocks the caller (the process scope on IO); one preference read when there is nothing to close.
     */
    internal fun requestPairingClose(context: Context, trigger: PairingRefreshRunner.CloseTrigger, wake: PairingWake? = null) {
        val app = context.applicationContext
        com.baba.callvault.ProcessScope.scope.launch(Dispatchers.IO) {
            try {
                PairingRefreshRunner.closeOnly(app, trigger)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                say(app, "close-request-failed", SafeLine.of(WdLines.DC_WORK_FAILED, Arg.cls(e)))
            } finally {
                wake?.release()
            }
        }
    }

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
        signalSeq.incrementAndGet()
        armWindowUntil = nowElapsed + DuringCallsWdPolicy.ARM_WINDOW_MS
        lastActivityAt = nowElapsed
    }

    /** The call went idle: ask for the release check once the quiet time has passed. */
    fun onCallIdle(nowElapsed: Long = SystemClock.elapsedRealtime()) {
        armWindowUntil = 0L // the ask is over: a recorder death in the quiet time must not switch the switch back on (design §7.4)
        lastActivityAt = nowElapsed
        postDelayed?.invoke(DuringCallsWdPolicy.RELEASE_IDLE_MS + 500L)
    }

    /** A Wi-Fi join: check the new network once Android has settled it. */
    fun onWifiJoined() {
        cachedTrust = null // a different network: not judged until the worker has read it
        unreadableNetwork = false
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

    /**
     * [armWindow] false is the recorder-down alert's question ("is the recorder down on purpose"): a ring's open window starts the recorder,
     * but does not turn a recorder that is still starting into an alert.
     */
    fun relaunchVerdict(
        context: Context,
        nowElapsed: Long = SystemClock.elapsedRealtime(),
        armWindow: Boolean = true,
    ): DuringCallsWdPolicy.Relaunch = DuringCallsWdPolicy.relaunch(
        modeActive = isActive(context),
        callUp = runCatching { CallInProgressGate.isCallInProgress(context) }.getOrNull(),
        armWindowOpen = armWindow && nowElapsed < armWindowUntil,
    )

    /**
     * Whether the switch-ON for this call's arm may pass the writer's call veto (G04-E, the emulator's call-loss bug): the mode is on, a ring, dial
     * or off-hook opened the window, and no recorder is connected (so there is nothing a write could drop). Asked again right before each write. Only
     * [AdbShell.writeWirelessDebuggingOn] asks it: switch-offs and USB debugging never do, so the release stays vetoed while a call is up.
     */
    fun armWriteMayPassCallVeto(context: Context, nowElapsed: Long = SystemClock.elapsedRealtime()): Boolean =
        isActive(context) && nowElapsed < armWindowUntil && !RecorderConnection.isConnected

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
        armWindowUntil = 0L // the signal opened the window before this verdict (memory only, no I/O); a ring that cannot arm asks for nothing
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

    /**
     * Starts the one worker (a tick, a join, a chosen mode, a call end, the user coming back to the app) on the process scope. Never blocks the caller.
     * [afterReturn]: the user is back in the app (the notice's tap lands there), so a refused network is asked again after
     * [DuringCallsWdPolicy.REPROBE_AFTER_RETURN_MS] instead of [DuringCallsWdPolicy.REPROBE_REFUSED_MS].
     */
    fun requestWork(context: Context, afterReturn: Boolean = false) {
        val app = context.applicationContext
        if (!isActive(app)) return
        val now = SystemClock.elapsedRealtime()
        if (working.get() && now - workStartedAt > WORK_STUCK_MS) working.set(false)
        if (!working.compareAndSet(false, true)) return
        workStartedAt = now
        // The process scope on IO (threading policy: no new raw thread); the settle and the read-back wait with delay(), never a blocked thread.
        com.baba.callvault.ProcessScope.scope.launch(Dispatchers.IO) {
            try {
                runWork(DuringCallsWdSteps(app), afterReturn)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                say(app, "work-failed", SafeLine.of(WdLines.DC_WORK_FAILED, Arg.cls(e)))
            } finally {
                working.set(false)
            }
        }
    }

    /** The user is back in the app: a network that was refused is asked again soon, not only after hours. */
    fun onUserReturned(context: Context) = requestWork(context, afterReturn = true)

    /** What the status line may say about the network now; null while it is unknown (no Wi-Fi, a join not yet judged, never read). */
    fun trustNow(): DuringCallsWdPolicy.Trust? = cachedTrust

    /** True when the network cannot be told from another (its identity is unreadable): the status line says so instead of "checking". */
    fun networkUnreadableNow(): Boolean = unreadableNetwork

    /** One pass of the worker: read the network, accept what the user allowed, check a new network, release after the call. */
    internal suspend fun runWork(steps: WorkSteps, afterReturn: Boolean, readBackDelayMs: Long = DuringCallsWdPolicy.PROBE_READBACK_MS) {
        refreshTrust(steps)
        noteUserOn(steps)
        steps.pairingClosePass()
        runStagedAlarm(steps)
        probeIfDue(steps, System.currentTimeMillis(), afterReturn, readBackDelayMs)
        releaseWithPairingRefresh(steps, SystemClock.elapsedRealtime())
        refreshTrust(steps)
        steps.pairingPlan()
    }

    /** The alarm's run (BabApps #496 T2), once, with the wakelock it was staged with released on every exit. */
    private suspend fun runStagedAlarm(steps: WorkSteps) {
        val wake = alarmWake.getAndSet(null) ?: return
        try {
            steps.pairingAlarmRefresh()
        } finally {
            wake.release()
        }
    }

    /**
     * The release (T1, BabApps #496): once the hold has cleared the pairing refresh runs FIRST, over the call's own connection and with the switch
     * still ours; the release follows as before. A held release (a call, a recording, an unreadable state, a user's switch) runs neither.
     */
    internal suspend fun releaseWithPairingRefresh(steps: WorkSteps, nowElapsed: Long) {
        if (releaseHoldNow(steps, nowElapsed) == null) steps.pairingRefreshBeforeRelease()
        releaseIfIdle(steps, nowElapsed)
    }

    private fun releaseHoldNow(steps: WorkSteps, nowElapsed: Long): DuringCallsWdPolicy.ReleaseHold? {
        val ownOn = steps.ledgerMayReleaseOwnOn() && steps.wdNow() == WdState.ON
        return DuringCallsWdPolicy.releaseHold(
            modeActive = steps.modeActive(),
            waiting = ownOn,
            callUp = steps.callUp(),
            recorderRecording = steps.recorderRecording(),
            idleMs = nowElapsed - lastActivityAt,
        )
    }

    private fun refreshTrust(steps: WorkSteps) {
        val connected = steps.wifi() == WifiState.CONNECTED
        val hash = if (connected) steps.networkHash() else null
        val trust = hash?.let { steps.trust(it) }
        val unreadable = connected && hash == null
        val changed = trust != cachedTrust || unreadable != unreadableNetwork
        cachedTrust = trust
        unreadableNetwork = unreadable
        // The status line reads these two without I/O, so it only learns of a change when it is told (a join or a process start leaves it on "checking").
        if (changed) runCatching { onStatusChanged?.invoke() }
    }

    /**
     * Wireless debugging reads ON on a network not yet judged, and the switch is not ours (the user's): said once, and nothing more. An on read
     * does not prove "Always allow on this network" (it may be a one-time Allow, or the user turned it on for another reason), and trusting
     * the network on it would let the gate switch it on in a call, where Android's prompt costs the call. Only the probe proves it: it runs
     * when the switch is off again (a skipped probe says WD_ALREADY_ON until then) and the notice stays until it has.
     */
    internal fun noteUserOn(steps: WorkSteps) {
        if (!steps.modeActive() || probing.get()) return
        if (steps.wifi() != WifiState.CONNECTED || steps.wdNow() != WdState.ON || steps.ledgerMayReleaseOwnOn()) return
        val hash = steps.networkHash() ?: return
        if (steps.trust(hash) == DuringCallsWdPolicy.Trust.TRUSTED) return
        steps.say("user-on-unjudged", SafeLine.of(WdLines.DC_USER_ON_NOT_PROOF))
    }

    /** The trust probe's inputs, read now and judged by the policy; each read can fail safely inside [steps]. */
    private fun probeSkipNow(steps: WorkSteps, hash: String?, nowWall: Long, afterReturn: Boolean): DuringCallsWdPolicy.ProbeSkip? =
        DuringCallsWdPolicy.probeSkip(
            modeActive = steps.modeActive(),
            callUp = steps.callUp(),
            wifi = steps.wifi(),
            trust = steps.trust(hash),
            wdNow = steps.wdNow(),
            wish = steps.wish(),
            autoBlocked = steps.autoBlocked(),
            writeState = steps.writeState(),
            refusedReprobeDue = steps.refusedReprobeDue(hash, nowWall, afterReturn),
        )

    internal suspend fun probeIfDue(steps: WorkSteps, nowWall: Long, afterReturn: Boolean, readBackDelayMs: Long) {
        val hash = steps.networkHash()
        val skip = probeSkipNow(steps, hash, nowWall, afterReturn)
        if (skip != null) {
            if (skip != DuringCallsWdPolicy.ProbeSkip.NOT_THIS_MODE) steps.say("probe-skip-$skip", SafeLine.of(WdLines.DC_PROBE_SKIPPED, Arg.code(skip)))
            return
        }
        if (hash == null) {
            steps.say("probe-unreadable", SafeLine.of(WdLines.DC_PROBE_NETWORK_UNREADABLE))
            return
        }
        probing.set(true)
        try {
            if (!steps.enableWd()) {
                steps.say("probe-not-written", SafeLine.of(WdLines.DC_PROBE_NOT_WRITTEN))
                return
            }
            delay(readBackDelayMs)
            val verdict = DuringCallsWdPolicy.probeVerdict(steps.wdNow())
            steps.say("probe-$verdict", SafeLine.of(WdLines.DC_PROBE_VERDICT, Arg.code(verdict)))
            when (verdict) {
                DuringCallsWdPolicy.ProbeVerdict.TRUSTED -> steps.markTrusted(hash)
                DuringCallsWdPolicy.ProbeVerdict.REFUSED -> {
                    steps.markRefused(hash, nowWall)
                    steps.tellRefused()
                }
                DuringCallsWdPolicy.ProbeVerdict.UNKNOWN -> Unit
            }
        } finally {
            probing.set(false)
        }
        // Ours and idle: the probe's on is switched off at once (the owner check and the call veto are the release's own).
        steps.release("network check")
    }

    internal fun releaseIfIdle(steps: WorkSteps, nowElapsed: Long) {
        val ownOn = steps.ledgerMayReleaseOwnOn() && steps.wdNow() == WdState.ON
        val hold = DuringCallsWdPolicy.releaseHold(
            modeActive = steps.modeActive(),
            waiting = ownOn,
            callUp = steps.callUp(),
            recorderRecording = steps.recorderRecording(),
            idleMs = nowElapsed - lastActivityAt,
        )
        if (hold != null) {
            if (hold != DuringCallsWdPolicy.ReleaseHold.NOT_THIS_MODE && hold != DuringCallsWdPolicy.ReleaseHold.NOT_WAITING) {
                steps.say("hold-$hold", SafeLine.of(WdLines.DC_RELEASE_HELD, Arg.code(hold)))
            }
            return
        }
        armWindowUntil = 0L // released: nothing may switch it on again until the next signal
        steps.release("call ended")
        steps.say("released", SafeLine.of(WdLines.DC_RELEASED))
    }

    /** The notice for a refused network; the failure of the post is said, never thrown. */
    internal fun tellNetworkRefused(context: Context) {
        runCatching { SilentFailureNotifier.noteDuringCallsNotRecorded(context, needsNetworkAllowed = true) }
            .onFailure { say(context, "notice-failed", SafeLine.of(WdLines.DC_NOTICE_FAILED, Arg.cls(it))) }
    }

    internal fun say(context: Context, key: String, line: SafeLine) {
        if (lastSaid.getAndSet(key) == key) return
        runCatching { TransportTimeline.event(context, line) }
    }

    /** Whether the live recorder is recording; null when it cannot say (a failed binder call), no recorder meaning not recording. */
    internal fun recorderRecording(): Boolean? {
        val service = RecorderConnection.service ?: return false
        return runCatching { service.isRecording }.getOrNull()
    }

    internal fun callUpNow(context: Context): Boolean? = runCatching { CallInProgressGate.isCallInProgress(context) }.getOrNull()

    internal fun forgetForTest() {
        armWindowUntil = 0L
        lastActivityAt = SystemClock.elapsedRealtime()
        probing.set(false)
        working.set(false)
        workStartedAt = 0L
        postDelayed = null
        lastSaid.set(null)
        cachedTrust = null
        unreadableNetwork = false
        onStatusChanged = null
        signalSeq.set(0L)
        alarmWake.getAndSet(null)?.release()
    }
}
