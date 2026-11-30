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
 * | reused, probe silent or timed out | | reconnect now, in this attempt, then wait for the shell on the fresh link |
 *
 * **Latency.** The probe is the same one round trip `waitForShellReady` starts with, capped at 1.5 s, so a live reused
 * connection costs exactly what it cost. A dead one used to burn the whole 6 s shell wait and then a second attempt's
 * reconnect; now it costs the 1.5 s cap and the reconnect starts in the same attempt. Nothing here sleeps, and no wait is
 * added before capture starts. The call's STOP is asked before the reconnect.
 *
 * The probe is on an OLD connection only: right after a connect it can fail on the libadb race the 2.5 s pause covers
 * (f61dc24a8), so a fresh connection is never probed here. `dropConnection` is not used: [reconnect] is `forceReconnect`.
 */
internal object ReusedConnectionProbe {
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
     * [reused]: attempt 0 found a live connection it did not make. [probe]: one bounded shell round trip. [reconnect]:
     * a forced reconnect. [stopped]: the call's STOP. [onDead]: says the one line.
     */
    fun next(reused: Boolean, probe: () -> Boolean, reconnect: () -> Boolean, stopped: () -> Boolean, onDead: () -> Unit): Next {
        if (!reused) return Next.WAIT_FOR_SHELL
        if (probe()) return Next.SHELL_READY
        if (stopped()) return Next.STOPPED
        onDead()
        return if (reconnect()) Next.WAIT_FOR_SHELL else Next.NOT_CONNECTED
    }
}
