/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The sideload hand-over's decision table (W5 G04-D2 §2.4), pure. The first matching row wins; the binder read (the stale daemon's
 * busy dump) is a lambda and runs LAST, only when every local rule passed. Counted failures and the persisted try counters live here
 * too, so the bound "3 counted tries per stale daemon lifetime, at least 60 s apart, across app restarts" is one tested function.
 */
internal object SideloadHandoverPolicy {

    /** Closed codes: the log's `HO_SKIP(code)`, said only when the code changes. */
    enum class Decision {
        RUN, NOT_THIS_MODE, NOT_NEEDED, GONE, NOT_STALE, ANSWERED, IN_FLIGHT, LAUNCHER_LIVE, GAVE_UP, BACKING_OFF, STALE_BUSY,
    }

    const val MAX_COUNTED_TRIES = 3
    const val MIN_GAP_MS = 60_000L

    /** Successor spawns per stale daemon per boot, counted or not: each costs a full app process start (r2b R2-M1). */
    const val MAX_SPAWNS = 6

    /**
     * The persisted try record for one stale daemon lifetime (`@DurablePrefs`): keyed by the stale daemon's pid + start ticks and by the
     * boot, so another daemon or a new boot starts again at zero. [lastFailElapsed] is on `elapsedRealtime`, valid only within [bootCount].
     */
    data class Tries(
        val stalePid: Int, val staleStartTicks: Long, val count: Int, val lastFailElapsed: Long, val bootCount: Int,
        val spawns: Int = 0, val lastSpawnElapsed: Long = 0L,
    ) {
        companion object {
            fun none(stalePid: Int, staleStartTicks: Long, bootCount: Int) = Tries(stalePid, staleStartTicks, 0, 0L, bootCount)
        }

        /** This record if it is still about the same daemon in the same boot, else a fresh zero one. */
        fun forDaemon(pid: Int, ticks: Long, boot: Int): Tries =
            if (pid == stalePid && ticks == staleStartTicks && boot == bootCount) this else none(pid, ticks, boot)

        /** One counted failure at [now] (refused by the daemon, no answer, timeout, OLD_NOT_ENDED). System acts are never counted. */
        /** A successor was spawned at [now] (the daemon said started, or may have): counted whatever its outcome (r2b R2-M1). */
        fun spawned(now: Long): Tries = copy(spawns = spawns + 1, lastSpawnElapsed = now)

        fun failed(now: Long): Tries = copy(count = count + 1, lastFailElapsed = now)
    }

    data class Inputs(
        val standaloneMode: Boolean,
        val recordingStopped: Boolean,
        /** A live recorder is held by the app. */
        val recorderHeld: Boolean,
        val handleAlive: Boolean,
        val installedApk: String?,
        val handleApk: String?,
        val phase: CallPhase.Phase,
        val inFlight: Boolean,
        val launcherLive: Boolean,
        val tries: Tries,
        val nowElapsed: Long,
    )

    /**
     * [staleBusy] answers whether the stale daemon is recording: true busy, false free, null no answer (busy). Called only when every
     * earlier row passed.
     */
    fun decide(i: Inputs, staleBusy: () -> Boolean?): Decision = when {
        !i.standaloneMode || i.recordingStopped -> Decision.NOT_THIS_MODE
        i.recorderHeld -> Decision.NOT_NEEDED
        !i.handleAlive -> Decision.GONE
        i.installedApk.isNullOrEmpty() || i.handleApk.isNullOrEmpty() || i.installedApk == i.handleApk -> Decision.NOT_STALE
        i.phase == CallPhase.Phase.ANSWERED -> Decision.ANSWERED
        i.inFlight -> Decision.IN_FLIGHT
        i.launcherLive -> Decision.LAUNCHER_LIVE
        i.tries.count >= MAX_COUNTED_TRIES || i.tries.spawns >= MAX_SPAWNS -> Decision.GAVE_UP
        i.tries.count > 0 && i.nowElapsed - i.tries.lastFailElapsed < MIN_GAP_MS -> Decision.BACKING_OFF
        // At least 60 s between spawns, whatever the last one ended in (a refusal that repeats on every tick must not spawn every tick).
        i.tries.spawns > 0 && i.nowElapsed - i.tries.lastSpawnElapsed < MIN_GAP_MS -> Decision.BACKING_OFF
        staleBusy() != false -> Decision.STALE_BUSY
        else -> Decision.RUN
    }
}
