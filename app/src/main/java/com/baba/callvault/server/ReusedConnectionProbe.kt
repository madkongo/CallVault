/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * What the launcher does between "ADB is connected" and "send the launch command" on its first attempt (G06-C, #212,
 * design §3.1).
 *
 * | Attempt 0 | Probe | Action |
 * |---|---|---|
 * | fresh connection (settled 2.5 s) | none | wait for the shell as before ([Next.WAIT_FOR_SHELL]) |
 * | reused, probe answers | one shell round trip | go on at once ([Next.SHELL_READY]) |
 * | reused, first probe silent, second answers | two probes | go on at once (a slow link, e.g. adbd waking from doze, is kept) |
 * | reused, both probes silent or timed out | | reconnect now, in this attempt, then wait for the shell on the fresh link |
 *
 * **Latency (pinned by tests, [ReusedConnectionProbeTest] and ReusedConnectionWiringTest).** A live reused connection costs
 * one probe (the round trip `waitForShellReady` starts with) and no sleep. A slow but live link is kept only if it answers within
 * the two probes, each capped at [FIRST_PROBE_CAP_MS] / [SECOND_PROBE_CAP_MS] (1.5 s each, 3 s in all). The old shell wait was 6 s,
 * so a link that answers between 3 s and 6 s is now reconnected (forceReconnect, plus the 2.5 s settle) where it used to be kept:
 * an ACCEPTED regression for that narrow band, chosen so a dead link is found in 3 s and not 6 s (design 3.1). A dead link costs
 * two capped probes (3 s) plus the reconnect's own 2.5 s settle = 5.5 s, against the 6 s shell wait plus a second attempt's
 * reconnect (8.5 s) it replaces. Nothing here sleeps. The call's STOP is asked before the second probe and before the reconnect.
 *
 * The probe is on an OLD connection only: right after a connect it can fail on the libadb race the 2.5 s pause covers
 * (f61dc24a8), so a fresh connection is never probed here. `dropConnection` is not used: [reconnect] is `forceReconnect`.
 */
internal object ReusedConnectionProbe {
    /** Cap of the first probe: the one round trip a live link has always cost. */
    const val FIRST_PROBE_CAP_MS = 1_500L

    /** Cap of the re-probe of a link that missed the first. First + second = the 3 s a link has to answer in before it is reconnected. */
    const val SECOND_PROBE_CAP_MS = 1_500L

    /** What the caller does next. */
    enum class Next {
        /** The reused connection answered: skip the shell wait. */
        SHELL_READY,

        /** No probe was made (a fresh connection, or a retry attempt): wait for the shell as today. */
        WAIT_FOR_SHELL,

        /** The probe failed and the reconnect gave no connection: count the attempt as not connected. */
        NOT_CONNECTED,

        /** The call's STOP arrived before the reconnect. */
        STOPPED,
    }

    /**
     * [reused]: attempt 0 found a live connection it did not make. [probe]: one shell round trip hard-capped at the given ms. [reconnect]:
     * a forced reconnect. [stopped]: the call's STOP. [onDead]: says the one line.
     */
    fun next(reused: Boolean, probe: (capMs: Long) -> Boolean, reconnect: () -> Boolean, stopped: () -> Boolean, onDead: () -> Unit): Next {
        if (!reused) return Next.WAIT_FOR_SHELL
        if (probe(FIRST_PROBE_CAP_MS)) return Next.SHELL_READY
        if (stopped()) return Next.STOPPED
        // One re-probe: a slow but live link (adbd waking from doze) must not be torn down on one 1.5 s miss.
        if (probe(SECOND_PROBE_CAP_MS)) return Next.SHELL_READY
        if (stopped()) return Next.STOPPED
        onDead()
        return if (reconnect()) Next.WAIT_FOR_SHELL else Next.NOT_CONNECTED
    }
}
