/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.integrations.adb.WifiState

/**
 * The pure rules the keep-alive uses to decide whether a relaunch is worth trying, kept out of the service so they are
 * unit-tested. Every rule here only ever makes an attempt cheaper or skips one that cannot work; none slows the
 * once-a-minute rhythm of an attempt that can.
 */
object RewarmDecisions {

    /**
     * Whether the Wi-Fi state lets a relaunch run (review C34). Only a proven "no Wi-Fi" blocks the Wireless debugging
     * path, and only when off-Wi-Fi recording is off (the loopback path needs no Wi-Fi). An unreadable state is not
     * evidence, and a Wi-Fi without internet while mobile data is up is still Wi-Fi: [WifiState.of] looks at every
     * network, not the default one, which is what the old default-network check got wrong.
     */
    fun wifiAllowsRelaunch(offlineRecording: Boolean, wifi: WifiState): Boolean =
        offlineRecording || wifi != WifiState.NOT_CONNECTED

    /** What the keep-alive does about a down daemon, given the notice that describes why recovery may be blocked. */
    enum class RelaunchPlan {
        /** Nothing can be dialled: stand down, as before. */
        STAND_DOWN,

        /** Wireless debugging is off by the user's choice but adbd answers on an already-open tcp port: dial that, never touch the switch. */
        VIA_OPEN_PORT,

        /**
         * The pairing is believed lost, but a probe is due (review C130 fix round): one connect that never writes the
         * Wireless-debugging switch. A success clears the loss; a failure stands down until the next probe.
         */
        PROBE_PAIRING,

        /** The ordinary relaunch path. */
        NORMAL,
    }

    /**
     * Review C34 retest (OP9 rf26): `WD_OFF_BY_USER` used to stand the keep-alive down at once, although adbd was
     * listening on loopback :5555 and had worked a minute earlier. Before standing down, ask the open port; only
     * when it does not answer is recovery really impossible. [openPortReachable] is a network probe, so it is
     * evaluated only for the one notice that needs it. The plan never includes turning Wireless debugging on.
     */
    fun relaunchPlan(
        notice: ReadinessNotice,
        consecutiveOpenPortFailures: Int,
        pairingProbeDue: Boolean = false,
        openPortReachable: () -> Boolean,
    ): RelaunchPlan = when (notice) {
        ReadinessNotice.NEEDS_WIFI -> RelaunchPlan.STAND_DOWN
        // Samsung Auto Blocker (BabApps #418) turns the switches off again at once: no relaunch can hold, and each one costs
        // ~40 s of battery. The keep-alive keeps looking (the key, the observer, the tick) and resumes when it clears.
        ReadinessNotice.AUTO_BLOCKER -> RelaunchPlan.STAND_DOWN
        // PAIRING_LOST: Android refused our pairing, so a normal relaunch churns the Wireless-debugging switch for
        // nothing (review C130). But the loss can be a flaky handshake and clears only on a successful connect, so
        // never stand down for good: one switch-free probe now and then (see [PairingProbeSchedule]).
        ReadinessNotice.PAIRING_LOST -> if (pairingProbeDue) RelaunchPlan.PROBE_PAIRING else RelaunchPlan.STAND_DOWN
        // The cap comes first so an exhausted back-off never probes: a port that answers but whose launch keeps
        // failing would otherwise re-run the launch every minute for ever (and, if Android forgot our key, show
        // "Allow USB debugging?" every minute).
        ReadinessNotice.WD_OFF_BY_USER ->
            if (consecutiveOpenPortFailures >= MAX_OPEN_PORT_FAILURES) RelaunchPlan.STAND_DOWN
            // A probe that throws is "not reachable", never a dead keep-alive thread.
            else if (runCatching(openPortReachable).getOrDefault(false)) RelaunchPlan.VIA_OPEN_PORT
            else RelaunchPlan.STAND_DOWN
        else -> RelaunchPlan.NORMAL
    }

    /** Consecutive "daemon down" readings before the keep-alive relaunches — debounces a transient binder blip into no action. */
    const val DOWN_STREAK_THRESHOLD = 2

    /**
     * The down streak after one watchdog tick (review C48). A live daemon clears it. The first tick of a keep-alive
     * that BOOT started counts as already debounced: nothing was recorded before it, so there is no blip to wait out,
     * and waiting a whole tick (60 s) for a second reading is what left the recorder down for 1-2 minutes after a
     * reboot. Any other first tick is debounced like every other.
     */
    fun downStreakAfterTick(previous: Int, alive: Boolean, firstTickAfterBoot: Boolean): Int = when {
        alive -> 0
        firstTickAfterBoot -> maxOf(previous + 1, DOWN_STREAK_THRESHOLD)
        else -> previous + 1
    }

    /**
     * Whether a Wi-Fi network becoming available should trigger a relaunch (review C48): the recorder is down and the ADB
     * transport is in use. Everything else (throttle, Wi-Fi/readiness stand-down, user-off rules, call guards) is
     * `maybeRewarm`'s own, so this only decides whether to ask.
     */
    fun shouldRelaunchOnWifiJoin(usesAdb: Boolean, daemonAlive: Boolean): Boolean = usesAdb && !daemonAlive

    /**
     * Whether a finished pairing probe asks for an immediate, unthrottled relaunch (review C130 fix round): only a probe that
     * connected. The request is made after the probe's own rewarm slot is released, so the gate's throttle (which that
     * slot just started) does not swallow it; the readiness and single-flight guards still apply. During a call the protection is the
     * launcher's, as on every tick: a connected recorder returns at once and a recording daemon is left alone.
     */
    fun forceRelaunchAfterProbe(result: PairingProbe.Result): Boolean = result == PairingProbe.Result.CONNECTED

    /** Failed launches through the open port, in a row, before the keep-alive stands down as it did before this path existed. */
    const val MAX_OPEN_PORT_FAILURES = 3
}

/**
 * Held while a recording runs on the local ADB fallback (review C89): that recording rides the same ADB connection a
 * relaunch would drop or reconfigure, so the keep-alive must leave it alone until the call ends. A counter, so two
 * overlapping sessions release it only when both are done, and a stray extra [exit] cannot make it negative.
 *
 * A lease that is never released (a missed exit) must not block relaunches for ever: it counts as released
 * [maxHoldMs] after it was taken (or last renewed by another [enter]), and [expireIfStale] says so once so the caller
 * can write one always-on line.
 */
class LocalFallbackLease(
    private val maxHoldMs: Long = MAX_HOLD_MS,
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    private var holders = 0
    private var heldSinceMs = 0L

    /** True while held and not past [maxHoldMs]. */
    @get:Synchronized
    val active: Boolean get() = holders > 0 && clock() - heldSinceMs < maxHoldMs

    @Synchronized
    fun enter() {
        holders++
        heldSinceMs = clock()
    }

    @Synchronized
    fun exit() {
        if (holders > 0) holders--
    }

    /** Drops a lease held longer than [maxHoldMs]. True only on the call that dropped it. */
    @Synchronized
    fun expireIfStale(): Boolean {
        if (holders == 0 || clock() - heldSinceMs < maxHoldMs) return false
        holders = 0
        return true
    }

    companion object {
        /** Longer than any call worth recording; a hold past this is a missed release, not a call. */
        const val MAX_HOLD_MS = 3 * 60 * 60_000L

        /** The process-wide lease the recording engine holds and the keep-alive reads. */
        val shared = LocalFallbackLease()
    }
}

/** The run of failed open-port launches [RewarmDecisions.relaunchPlan] caps. Thread-safe: the keep-alive thread and the switch observer both touch it. */
class OpenPortFailures {
    private val failures = java.util.concurrent.atomic.AtomicInteger(0)
    val count: Int get() = failures.get()
    fun recordFailure(): Int = failures.incrementAndGet()
    fun reset() = failures.set(0)
}

/**
 * "This keep-alive was started by a boot": read once by the FIRST watchdog tick, whatever that tick finds, then gone
 * (review C48 fix round). A flag cleared only on a down tick stayed set for the whole uptime when the recorder was up,
 * so a transient down hours later skipped the debounce.
 */
class BootStartTick {
    @Volatile private var pending = false
    fun arm() { pending = true }

    /** True only for the first call after [arm]; every tick calls it, down or up. */
    fun consume(): Boolean {
        val was = pending
        pending = false
        return was
    }
}

/**
 * When the keep-alive may probe a lost pairing (review C130 fix round). PairingLoss admits that three refusals can be a
 * flaky handshake, and it clears only on a successful connect, which a stood-down keep-alive never tries. So every
 * [INTERVAL_MS] one probe runs; a Wi-Fi join or the screen coming on ([nudge]) may bring it forward, but never closer
 * than [MIN_SPACING_MS] to the last one. Thread-safe.
 */
class PairingProbeSchedule {
    private var lastAtMs: Long? = null
    private var nudged = false

    @Synchronized fun nudge() { nudged = true }

    @Synchronized fun due(nowMs: Long): Boolean {
        val last = lastAtMs ?: return true
        val since = nowMs - last
        return since >= INTERVAL_MS || (nudged && since >= MIN_SPACING_MS)
    }

    /** Call when a probe starts (due or not): the next one is measured from here. */
    @Synchronized fun markTried(nowMs: Long) {
        lastAtMs = nowMs
        nudged = false
    }

    companion object {
        const val INTERVAL_MS = 20 * 60_000L
        const val MIN_SPACING_MS = 2 * 60_000L
    }
}

/**
 * One short, cancellable look at whether a lost pairing works again (review C130 fix round). It is NOT a recorder launch:
 * it makes one Wireless-debugging connect that never writes the switch and never uses a route that can show
 * "Allow USB debugging?", and stops. It never joins or leads a recorder bring-up, so a call can never inherit its limits;
 * a success only clears the loss, and the ordinary relaunch then brings the recorder up. Each step first asks [isCancelled].
 */
object PairingProbe {
    /** The connect's own budget (the mDNS look adds [com.baba.callvault.integrations.adb.ConnectBeforeEnable.LOOK_MDNS_MS]). */
    const val CONNECT_BUDGET_MS = 3_000L

    /** The most one probe can take: the mDNS look plus the connect. */
    const val MAX_RUN_MS = com.baba.callvault.integrations.adb.ConnectBeforeEnable.LOOK_MDNS_MS + CONNECT_BUDGET_MS

    enum class Result { CONNECTED, REFUSED, BUSY, CANCELLED_BEFORE_CONNECT, CANCELLED_AFTER_CONNECT }

    /** [connect] returns null when the ADB connect lock is busy (the probe never queues for it). */
    fun run(isCancelled: () -> Boolean, connect: () -> Boolean?, onConnected: () -> Unit): Result {
        if (isCancelled()) return Result.CANCELLED_BEFORE_CONNECT
        val connected = connect() ?: return Result.BUSY
        if (isCancelled()) return Result.CANCELLED_AFTER_CONNECT
        if (!connected) return Result.REFUSED
        onConnected()
        return Result.CONNECTED
    }
}

/** Lets a call's bring-up cancel a running [PairingProbe] and wait (bounded) for it to be gone. */
class PairingProbeGate {
    private val monitor = Object()
    private var running = false
    private var cancelled = false

    fun tryStart(): Boolean = synchronized(monitor) {
        if (running) return false
        running = true
        cancelled = false
        true
    }

    fun isCancelled(): Boolean = synchronized(monitor) { cancelled }

    fun finish() = synchronized(monitor) {
        running = false
        monitor.notifyAll()
    }

    /** Cancels a running probe and waits up to [maxWaitMs] for it to finish; true when none is running on return. */
    fun cancelAndAwait(maxWaitMs: Long): Boolean = synchronized(monitor) {
        if (!running) return true
        cancelled = true
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (running) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return false
            monitor.wait(left)
        }
        true
    }

    companion object { val shared = PairingProbeGate() }
}
