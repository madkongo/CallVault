/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/**
 * Slows the keep-alive's relaunch loop while Wireless debugging keeps publishing no connect service
 * (BabApps item 143).
 *
 * A Pixel 8 retried about every minute for 5.5 hours, each try ~36 s of mDNS wait plus a port search and each
 * ending the same way. Repeating an attempt that cannot change its answer only burns battery and the shell's
 * time. After [freeAttempts] failures in a row the next try waits [baseMs], then twice that, up to [capMs];
 * anything that can change the answer ([reset]: Wi-Fi joined or lost, Wireless debugging switched) or a
 * connection ([recordConnected]) starts over at once. A forced relaunch (a binder death, the user's own
 * switch) never asks this class. Thread-safe; free of Android types.
 */
class ConnectServiceBackoff(
    private val freeAttempts: Int = DEFAULT_FREE_ATTEMPTS,
    private val baseMs: Long = DEFAULT_BASE_MS,
    private val capMs: Long = DEFAULT_CAP_MS,
) {
    /** [allowed] false means skip this try; [retryInMs] is how long until one is allowed; [streak] the failures so far. */
    data class Verdict(val allowed: Boolean, val retryInMs: Long, val streak: Int)

    private var streak = 0
    private var lastFailureAtMs = 0L

    /** Whether an un-forced relaunch may run at [nowMs]. */
    @Synchronized
    fun check(nowMs: Long): Verdict {
        if (streak <= freeAttempts) return Verdict(true, 0L, streak)
        val wait = delayFor(streak)
        val remaining = lastFailureAtMs + wait - nowMs
        return if (remaining <= 0L) Verdict(true, 0L, streak) else Verdict(false, remaining, streak)
    }

    /** An attempt ended with no Wireless-debugging connect service anywhere. */
    @Synchronized
    fun recordNoService(nowMs: Long) {
        streak++
        lastFailureAtMs = nowMs
    }

    /** A connection was made: nothing to back off from. Returns true if a backoff was in force. */
    @Synchronized
    fun recordConnected(): Boolean = clear()

    /** Something that can change the answer happened. Returns true if a backoff was in force (worth a log line). */
    @Synchronized
    fun reset(): Boolean = clear()

    /** Two failures in a row say "no service" is not a blip: the notice may name it. */
    @Synchronized
    fun noServiceRepeated(): Boolean = streak >= REPEATED_AT

    @Synchronized
    fun streak(): Int = streak

    private fun clear(): Boolean {
        val wasBacking = streak > freeAttempts
        streak = 0
        lastFailureAtMs = 0L
        return wasBacking
    }

    private fun delayFor(failures: Int): Long {
        val doublings = (failures - freeAttempts - 1).coerceIn(0, 20)
        return (baseMs shl doublings).coerceAtMost(capMs)
    }

    companion object {
        const val DEFAULT_FREE_ATTEMPTS = 3
        const val DEFAULT_BASE_MS = 2 * 60_000L
        const val DEFAULT_CAP_MS = 10 * 60_000L
        const val REPEATED_AT = 2

        /** The one instance for the process: attempts come from the keep-alive, calls and the app alike. */
        val shared = ConnectServiceBackoff()

        /**
         * Only "Wireless debugging published no connect service" feeds the back-off. Android putting the switch back off
         * has its own typed rule, [WirelessDebuggingRefusalLatch], terminal until the network changes or the user acts;
         * counting it here too would run two rules for one cause. Lock busy, no Wi-Fi and the rest say nothing about
         * whether the service exists.
         */
        internal fun feedsBackoff(outcome: AdbShell.BaseConnect): Boolean = outcome == AdbShell.BaseConnect.NO_ADB_SERVICE
    }
}
