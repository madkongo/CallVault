/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines

/** Android's own report of whether adbd is running — `init.svc.adbd`, which any app may read. */
enum class AdbdState {
    RUNNING,
    STOPPED,

    /** Unreadable, empty, or in between (`restarting`). Never treated as "down". */
    UNKNOWN;

    companion object {
        fun of(value: String?): AdbdState = when (value?.trim()) {
            "running" -> RUNNING
            "stopped" -> STOPPED
            else -> UNKNOWN
        }
    }
}

/** What CallVault may do about a stopped adbd. */
enum class AdbdRevival {
    NOTHING,

    /** Both switches off: switching Wireless debugging on starts adbd. */
    ENABLE_WIRELESS_DEBUGGING,

    /**
     * Wireless debugging reads on but adbd is stopped — what turning USB debugging off leaves behind. Only a
     * change of the switch makes AdbService start adbd again, so it is switched off and back on.
     */
    CYCLE_WIRELESS_DEBUGGING,

    /** No Wi-Fi, so Wireless debugging cannot run; writing it would be undone. */
    NEEDS_WIFI,

    /** No WRITE_SECURE_SETTINGS; only the user can change the switches. */
    NO_GRANT,
}

/** Why [AdbdRevivalPolicy] chose what it did — one per branch, so the log can name the real one (GH89-2). */
enum class AdbdRevivalReason(val text: String) {
    ADBD_NOT_STOPPED("adbd does not read stopped"),
    SHIZUKU_SERVER_ANSWERS("a Shizuku server still answers, which proves adbd is up (a server not proven to run as root, uid 0, is taken as adbd's child)"),
    AUTO_BLOCKER("Samsung Auto Blocker is turning the debugging switches off; writing them again only restarts the fight (BabApps #418)"),
    USB_ON_WAITING_FOR_INIT("USB debugging reads on and adbd was first seen stopped just now; init gets a chance to restart it"),
    USB_ON_STUCK_CYCLE("USB debugging reads on but adbd has stayed stopped; init is not restarting it"),
    USB_ON_STUCK_WD_OFF("USB debugging reads on and adbd has stayed stopped, but Wireless debugging reads off, so there is nothing of ours to cycle"),
    USB_ON_STUCK_NOT_OURS("USB debugging reads on and adbd has stayed stopped, but the switches are not ours to cycle here (Shizuku mode, or the user turned Wireless debugging off)"),
    USB_ON_STUCK_WD_OURS_RELEASED("USB debugging reads on and adbd has stayed stopped; Wireless debugging reads off because CallVault released its own on, so it is ours to put back (#391)"),
    USB_ON_STUCK_WD_UNKNOWN("USB debugging reads on and adbd has stayed stopped; Wireless debugging cannot be read, so it is written on once (an on over a hidden on is harmless) (#391/#262)"),
    USB_ON_STUCK_WD_UNKNOWN_TRIED("USB debugging reads on and adbd has stayed stopped; Wireless debugging cannot be read and the one switch-on for this stop was already written"),
    USB_ON_STUCK_OFF_WIFI("adbd stopped and only Wi-Fi can restart it: USB debugging reads on but adbd has stayed stopped, there is no Wi-Fi, and the off-Wi-Fi listener lives inside adbd (#391)"),
    NO_WIFI("no Wi-Fi, so Wireless debugging cannot run"),
    NO_GRANT("WRITE_SECURE_SETTINGS is not granted"),
    WD_ON_CYCLE("Wireless debugging reads on while adbd is stopped (what turning USB debugging off leaves)"),
    MAY_NOT_ENABLE("both switches read off and we may not switch Wireless debugging on here (Shizuku mode, or the user turned it off)"),
    BOTH_OFF_ENABLE("both switches read off"),
}

data class AdbdRevivalDecision(val revival: AdbdRevival, val reason: AdbdRevivalReason)

/**
 * The inputs G04-B added to the revival (design W1-G04 §2.2), kept apart so the older call sites stay as they were.
 *
 * @param shizukuUid the answering Shizuku server's uid, parsed from its identity; null when it could not be read (the veto stays).
 * @param wdUnknown nothing could read Wireless debugging (a redacted read and no recorder to ask): not the same as off.
 * @param wdUnknownEnableSpent the one switch-on for an unreadable switch was already written during this stop.
 * @param wdReleasedByUs the ledger's last known change is an off written by CallVault (only [WdLedger.mayReleaseOwnOn] writes one,
 *   so the on before it was ours) and the user's wish is not WANTS_OFF.
 * @param loopbackArmed CallVault's off-Wi-Fi listener (`service.adb.tcp.port`) is armed.
 */
data class RevivalExtras(
    val shizukuUid: Int? = null,
    val wdUnknown: Boolean = false,
    val wdUnknownEnableSpent: Boolean = false,
    val wdReleasedByUs: Boolean = false,
    val loopbackArmed: Boolean = false,
)

/**
 * N2-036: a Shizuku server that answers proves adbd is up only when it is adbd's child (uid 2000). One proven to run as root (uid 0, Sui or
 * root Shizuku) does not live in adbd, so it never vetoes a revival. Anything not proven (an unreadable or unparsed identity) keeps the veto.
 */
object ShizukuVeto {
    const val ROOT_UID = 0
    fun liftedByUid(uid: Int?): Boolean = uid == ROOT_UID

    /** The words for the decision line: which uid answered and what that did to the veto. */
    fun describe(uid: Int?, identity: String): String = line(uid, identity).render()

    /** [describe] as a typed line (BabApps #484, A1); the identity is Shizuku's own text, shaped as text. */
    fun line(uid: Int?, identity: String): SafeLine = when (uid) {
        null -> SafeLine.of(AdbLines.RV_VETO_UNKNOWN, AdbWords.shizukuIdentity(identity))
        ROOT_UID -> SafeLine.of(AdbLines.RV_VETO_ROOT)
        else -> SafeLine.of(AdbLines.RV_VETO_CHILD, Arg.uid(uid))
    }
}

/**
 * How long `init.svc.adbd` has been reading stopped, as the revival logic has seen it. [checks] counts
 * sightings at least [AdbdStoppedTracker.MIN_GAP_MS] apart, so the switch observer and the keep-alive
 * arriving together are one sighting, not two.
 */
data class AdbdStoppedStreak(val checks: Int, val stoppedForMs: Long)

/**
 * Counts consecutive stopped readings of adbd. Thread-safe: the revival path and the keep-alive tick both feed it.
 *
 * A streak is only real while it is kept alive by looks: a sighting more than [STALE_GAP_MS] after the last one
 * starts a new streak (H1). Without that an old stop plus a brief one days later read as "stopped for days" and
 * cycled Wireless debugging on a healthy phone. Any reading other than stopped ends the streak at once.
 */
class AdbdStoppedTracker {
    private var firstMs = -1L
    private var lastCountedMs = -1L
    private var lastSeenMs = -1L
    private var continuousFirstMs = -1L
    private var checks = 0

    /**
     * How long adbd has read stopped **without a gap** of more than [CONTINUOUS_GAP_MS] between looks, as of the last
     * [observe]. This, not the streak, is what a wait loop may give up on (R1): a stale sighting from a keep-alive tick a
     * minute ago keeps the streak alive for the cycle decision but says nothing about the restart being waited on now.
     */
    @Volatile var continuousStoppedMs = 0L
        private set

    @Synchronized
    fun observe(state: AdbdState, nowMs: Long): AdbdStoppedStreak {
        if (state != AdbdState.STOPPED) {
            firstMs = -1L; lastCountedMs = -1L; lastSeenMs = -1L; continuousFirstMs = -1L; checks = 0
            continuousStoppedMs = 0L
            return AdbdStoppedStreak(0, 0)
        }
        if (firstMs >= 0 && nowMs - lastSeenMs > STALE_GAP_MS) {
            firstMs = -1L; checks = 0
        }
        if (firstMs < 0) {
            firstMs = nowMs; lastCountedMs = nowMs; checks = 1
        } else if (nowMs - lastCountedMs >= MIN_GAP_MS) {
            lastCountedMs = nowMs; checks++
        }
        if (continuousFirstMs < 0 || (lastSeenMs >= 0 && nowMs - lastSeenMs > CONTINUOUS_GAP_MS)) continuousFirstMs = nowMs
        continuousStoppedMs = nowMs - continuousFirstMs
        lastSeenMs = nowMs
        return AdbdStoppedStreak(checks, nowMs - firstMs)
    }

    companion object {
        const val MIN_GAP_MS = 5_000L

        /** Looks closer together than this are one continuous stop, for the waits (R1). */
        const val CONTINUOUS_GAP_MS = 10_000L

        /**
         * Looks further apart than this are not one streak. The keep-alive ticks every 60 s, so 60 s itself would
         * be a coin flip against its jitter and a real stuck adbd could never accumulate; two ticks and a margin.
         */
        const val STALE_GAP_MS = 150_000L
    }
}

/**
 * Limits on Wireless-debugging cycles (H2, R2). Thread-safe.
 *
 * - After a cycle that left adbd not running: at most one per [BASE_MS], doubling to [CAP_MS].
 * - After one that worked: still [BASE_MS] before the next, so a phone whose USB rule stops adbd again seconds later
 *   does not ping-pong every minute.
 * - Whatever the outcome, at most [MAX_CYCLES_PER_WINDOW] per [WINDOW_MS].
 * - The spacing and the doubling are cleared only after adbd has stayed running for [STABLE_RUNNING_MS]; a running
 *   reading right after a cycle proves nothing. The per-window count is never cleared, only aged out.
 */
class AdbdRevivalBackoff {
    @Volatile var nextAllowedMs = 0L
        private set
    @Volatile var lastDelayMs = 0L
        private set
    private var runningSinceMs = -1L
    private val cycleTimes = ArrayDeque<Long>()

    @Synchronized
    fun mayCycle(nowMs: Long): Boolean = blockLine(nowMs) == null

    /** Why no cycle may run now, or null. The text is for the log. */
    fun blockReason(nowMs: Long): String? = blockLine(nowMs)?.render()

    /** [blockReason] as a typed line (BabApps #484, A1): the always-on lines carry it as an argument. */
    @Synchronized
    fun blockLine(nowMs: Long): SafeLine? {
        prune(nowMs)
        if (cycleTimes.size >= MAX_CYCLES_PER_WINDOW) {
            return SafeLine.of(AdbLines.RV_BACKOFF_MAX, Arg.count(MAX_CYCLES_PER_WINDOW), Arg.count(MAX_CYCLES_PER_WINDOW))
        }
        if (nowMs < nextAllowedMs) return SafeLine.of(AdbLines.RV_BACKOFF_RECENT, Arg.seconds((nextAllowedMs - nowMs) / 1000))
        return null
    }

    /** A cycle just finished; [adbdRunning] is what adbd read afterwards. */
    @Synchronized
    fun onCycleEnded(now: Long, adbdRunning: Boolean) {
        cycleTimes.addLast(now)
        prune(now)
        if (!adbdRunning) lastDelayMs = if (lastDelayMs == 0L) BASE_MS else minOf(lastDelayMs * 2, CAP_MS)
        nextAllowedMs = now + (if (adbdRunning && lastDelayMs == 0L) BASE_MS else lastDelayMs)
        runningSinceMs = -1L
    }

    /** adbd read running at [now]. Only a long enough unbroken run clears the spacing. */
    @Synchronized
    fun onRunningSeen(now: Long) {
        if (runningSinceMs < 0) runningSinceMs = now
        if (now - runningSinceMs >= STABLE_RUNNING_MS) { nextAllowedMs = 0L; lastDelayMs = 0L }
    }

    /** adbd read anything but running: the unbroken run starts over. */
    @Synchronized
    fun onNotRunningSeen() { runningSinceMs = -1L }

    /** Tests only: a fresh back-off (the revival's is process-wide). */
    @Synchronized
    internal fun resetForTest() { nextAllowedMs = 0L; lastDelayMs = 0L; runningSinceMs = -1L; cycleTimes.clear() }

    private fun prune(now: Long) {
        while (cycleTimes.isNotEmpty() && now - cycleTimes.first() >= WINDOW_MS) cycleTimes.removeFirst()
    }

    companion object {
        const val BASE_MS = 10 * 60_000L
        const val CAP_MS = 2 * 60 * 60_000L
        const val STABLE_RUNNING_MS = 5 * 60_000L
        const val WINDOW_MS = 60 * 60_000L
        const val MAX_CYCLES_PER_WINDOW = 3
    }
}

/**
 * Switching Wireless debugging off and on restarts adbd and drops every shell child, the recorder included. So
 * never while a call is up (M4: a recording may be running, or about to start), and never while a recorder is
 * connected (it is the proof adbd is up, whatever `init.svc.adbd` says).
 *
 * N2-010 (design W1-G04 §2.1): a call does not veto a cycle when there is nothing a cycle could drop ([NothingToProtect]):
 * adbd stopped, no recorder reachable, no local-fallback recording and no app-call session. Refusing then only keeps the call
 * unrecorded. An unreadable call state (null) still counts as a call; only [NothingToProtect] overrides it.
 */
object AdbdCycleGuard {
    /** Why a cycle must not run now, or null when it may. [callInProgress] null = the call state could not be read. */
    fun blockReason(callInProgress: Boolean?, recorderConnected: Boolean, nothingToProtect: Boolean = false): String? =
        blockLine(callInProgress, recorderConnected, nothingToProtect)?.render()

    /** [blockReason] as a typed line (BabApps #484, A1). */
    fun blockLine(callInProgress: Boolean?, recorderConnected: Boolean, nothingToProtect: Boolean = false): SafeLine? = when {
        recorderConnected -> SafeLine.of(AdbLines.RV_GUARD_RECORDER)
        nothingToProtect -> null
        callInProgress == null -> SafeLine.of(AdbLines.RV_GUARD_CALL_UNREADABLE)
        callInProgress -> SafeLine.of(AdbLines.RV_GUARD_CALL)
        else -> null
    }
}

/**
 * N2-010: whether a Wireless-debugging cycle could drop anything at all. True only when every input positively says so:
 * adbd reads STOPPED, no recorder binder is held, a ping of the recorder failed (no binder, a dead one, a timeout or a throw:
 * [recorderPingAlive] false), no recording runs on the local ADB fallback, and no app-call (VoIP) session is up in this app.
 * An adbd that reads RUNNING or UNKNOWN protects whatever may be running on it.
 */
object NothingToProtect {
    fun of(adbd: AdbdState, recorderConnected: Boolean, recorderPingAlive: Boolean, localFallbackActive: Boolean, voipSessionActive: Boolean): Boolean =
        adbd == AdbdState.STOPPED && !recorderConnected && !recorderPingAlive && !localFallbackActive && !voipSessionActive
}

/**
 * Decides how to bring adbd back. Free of `Context` so every branch is tested.
 *
 * Why it exists, measured 2026-09-14 (docs/dev-notes/2026-09-14-debugging-switches-model.md):
 * stock `init.usb.configfs.rc` has `on property:sys.usb.config=none … stop adbd`, so turning USB debugging
 * off stops adbd **even with Wireless debugging on**. AdbService does not restart it, because from its
 * point of view Wireless debugging never changed. On the OP9, switching Wireless debugging off and on
 * brought adbd back and left USB debugging off.
 */
object AdbdRevivalPolicy {

    /**
     * Stopped this long with USB debugging reading on: init is not going to restart it (GH89-1, ~48 h on an Honor).
     * Audit #4: was 30 s, which together with the minute tick put a recovery minutes behind the stop and let a call start
     * meanwhile go unrecorded. 10 s is still two looks at least [AdbdStoppedTracker.MIN_GAP_MS] apart with the cycle's own
     * guards (call, connected recorder, back-off) in front of it; init normally restarts adbd within about a second.
     * 📐 Chosen, not measured. Every early check is logged with its looks, so field reports can show whether init ever
     * restarted adbd between the first look and this one.
     */
    const val STUCK_AFTER_MS = 10_000L

    fun decide(
        adbd: AdbdState,
        usbDebuggingOn: Boolean,
        wirelessDebuggingOn: Boolean,
        wifi: WifiState,
        hasGrant: Boolean,
        mayEnable: Boolean = true,
        shizukuServerRunning: Boolean = false,
        stoppedStreak: AdbdStoppedStreak = AdbdStoppedStreak(checks = 1, stoppedForMs = 0),
        autoBlocked: Boolean = false,
        extra: RevivalExtras = RevivalExtras(),
    ): AdbdRevival = decideWithReason(
        adbd, usbDebuggingOn, wirelessDebuggingOn, wifi, hasGrant, mayEnable, shizukuServerRunning, stoppedStreak, autoBlocked, extra,
    ).revival

    /**
     * @param mayEnable Whether switching Wireless debugging ON from off is allowed here. False in Shizuku mode
     *   (CallVault does not own the switches there) and when the user turned the switch off themselves. A cycle
     *   of a switch that reads on is still allowed: it ends with the switch exactly as it was.
     * @param shizukuServerRunning Whether a Shizuku server answers right now. It is a shell-uid process hosted
     *   by adbd and dies with it, so one that answers is proof adbd is up whatever `init.svc.adbd` said a
     *   moment ago. Cycling on the stale reading would restart a live adbd and kill the server (#39). Only a server
     *   PROVEN to run as root ([RevivalExtras.shizukuUid] 0) is no such proof (N2-036): it does not live in adbd.
     * @param stoppedStreak how long adbd has read stopped. With USB debugging on, init normally restarts adbd
     *   within a moment, so the first sighting waits; but on an Honor BVL-N49 (Android 17, GH #89) it stayed
     *   stopped ~48 h with both switches reading on, and "init restarts it" blocked revival forever. Two spaced checks AND
     *   a stop past [STUCK_AFTER_MS] is that case: cycle Wireless debugging, the measured fix.
     */
    fun decideWithReason(
        adbd: AdbdState,
        usbDebuggingOn: Boolean,
        wirelessDebuggingOn: Boolean,
        wifi: WifiState,
        hasGrant: Boolean,
        mayEnable: Boolean = true,
        shizukuServerRunning: Boolean = false,
        stoppedStreak: AdbdStoppedStreak = AdbdStoppedStreak(checks = 1, stoppedForMs = 0),
        autoBlocked: Boolean = false,
        extra: RevivalExtras = RevivalExtras(),
    ): AdbdRevivalDecision {
        fun d(r: AdbdRevival, why: AdbdRevivalReason) = AdbdRevivalDecision(r, why)
        // A switch-on of ours from off still needs Wi-Fi and the grant; [why] names the branch that chose to write it.
        fun enableWith(why: AdbdRevivalReason) = when {
            wifi == WifiState.NOT_CONNECTED -> d(AdbdRevival.NEEDS_WIFI, AdbdRevivalReason.NO_WIFI)
            !hasGrant -> d(AdbdRevival.NO_GRANT, AdbdRevivalReason.NO_GRANT)
            else -> d(AdbdRevival.ENABLE_WIRELESS_DEBUGGING, why)
        }
        if (adbd != AdbdState.STOPPED) return d(AdbdRevival.NOTHING, AdbdRevivalReason.ADBD_NOT_STOPPED)
        if (shizukuServerRunning && !ShizukuVeto.liftedByUid(extra.shizukuUid)) return d(AdbdRevival.NOTHING, AdbdRevivalReason.SHIZUKU_SERVER_ANSWERS)
        // Samsung Auto Blocker turns both switches off again at once: every write (and every cycle) only restarts the fight.
        if (autoBlocked) return d(AdbdRevival.NOTHING, AdbdRevivalReason.AUTO_BLOCKER)
        if (usbDebuggingOn) {
            // Both: two looks AND stopped for a while (H1). One long-ago sighting is not a stuck adbd.
            val stuck = stoppedStreak.checks >= 2 && stoppedStreak.stoppedForMs >= STUCK_AFTER_MS
            if (!stuck) return d(AdbdRevival.NOTHING, AdbdRevivalReason.USB_ON_WAITING_FOR_INIT)
            // #391 off Wi-Fi: the armed listener lives inside adbd and only a Wi-Fi switch change restarts adbd here. The USB
            // 1->0->1 cycle waits for the D5 measurement (design §2.2); the default is this specific NEEDS_WIFI.
            if (wifi == WifiState.NOT_CONNECTED && extra.loopbackArmed) return d(AdbdRevival.NEEDS_WIFI, AdbdRevivalReason.USB_ON_STUCK_OFF_WIFI)
            if (!wirelessDebuggingOn) {
                // Shizuku mode does not own the switches, and a user-off switch is theirs: leave both alone.
                if (!mayEnable) return d(AdbdRevival.NOTHING, if (extra.wdUnknown || extra.wdReleasedByUs) AdbdRevivalReason.USB_ON_STUCK_NOT_OURS else AdbdRevivalReason.USB_ON_STUCK_WD_OFF)
                // #391/#262: the switch cannot be read. An on written over a hidden on is harmless; written once per stop, through the gate.
                if (extra.wdUnknown) {
                    return if (extra.wdUnknownEnableSpent) d(AdbdRevival.NOTHING, AdbdRevivalReason.USB_ON_STUCK_WD_UNKNOWN_TRIED)
                    else enableWith(AdbdRevivalReason.USB_ON_STUCK_WD_UNKNOWN)
                }
                // #391 on Wi-Fi: it reads off because WE released our own on (the ledger's last change is our off) and the user
                // does not want it off: it is our switch to put back (R-undo holds). Written as an on: the off half of a cycle is
                // already done, and cycleOffWrite stops a cycle on a switch that already reads off.
                if (extra.wdReleasedByUs) return enableWith(AdbdRevivalReason.USB_ON_STUCK_WD_OURS_RELEASED)
                // Never switches Wireless debugging on from off otherwise: only a switch that reads on is cycled.
                return d(AdbdRevival.NOTHING, AdbdRevivalReason.USB_ON_STUCK_WD_OFF)
            }
            // Shizuku mode does not own the switches, and a user-off switch is theirs: leave both alone.
            if (!mayEnable) return d(AdbdRevival.NOTHING, AdbdRevivalReason.USB_ON_STUCK_NOT_OURS)
        }
        return when {
            wifi == WifiState.NOT_CONNECTED -> d(AdbdRevival.NEEDS_WIFI, AdbdRevivalReason.NO_WIFI)
            !hasGrant -> d(AdbdRevival.NO_GRANT, AdbdRevivalReason.NO_GRANT)
            wirelessDebuggingOn -> d(
                AdbdRevival.CYCLE_WIRELESS_DEBUGGING,
                if (usbDebuggingOn) AdbdRevivalReason.USB_ON_STUCK_CYCLE else AdbdRevivalReason.WD_ON_CYCLE,
            )
            !mayEnable -> d(AdbdRevival.NOTHING, AdbdRevivalReason.MAY_NOT_ENABLE)
            else -> d(AdbdRevival.ENABLE_WIRELESS_DEBUGGING, AdbdRevivalReason.BOTH_OFF_ENABLE)
        }
    }

    /**
     * A switch-free launch (a pairing probe or the open-port path, see [AdbShell.withoutEnablingWirelessDebugging]) must not
     * write Wireless debugging in EITHER direction: a cycle writes it off first, and the guard then blocks the write back on,
     * which would leave off a switch the user had on (only undo switches we set). Any revival that would write the switch
     * becomes [AdbdRevival.NOTHING]; the caller logs the skip.
     */
    fun forSwitchFreeLaunch(revival: AdbdRevival, enableAllowed: Boolean): AdbdRevival =
        if (!enableAllowed && (revival == AdbdRevival.CYCLE_WIRELESS_DEBUGGING || revival == AdbdRevival.ENABLE_WIRELESS_DEBUGGING)) {
            AdbdRevival.NOTHING
        } else revival
}
