/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.system.health.OemKillText
import com.baba.callvault.system.health.OemKillText.ExitCause

/**
 * What the recorder does about an app that died idle and is now in the STOPPED state (BabApps #533, design 2.3). A user's Force stop
 * is respected; the phone's own cleaner leaves the same flag and is not a reason to leave the app dead. Pure: every read is an input,
 * and every unknown read ends in "leave it", never in a delivery.
 */
object StoppedReturnPolicy {

    /** How many returns after a phone kill one rolling 24 hours may hold; the next one is [Verdict.CAP_DAY] and the app is told. */
    const val MAX_RETURNS_PER_DAY = com.baba.callvault.system.health.OemReturnFact.RETURNS_PER_DAY

    const val WINDOW_MS = 24L * 60 * 60 * 1000

    /** A death this soon after our own return is a bounce (the phone killed it straight away again). */
    const val BOUNCE_WINDOW_MS = 10L * 60 * 1000

    const val MAX_FIRST_WAIT_MS = 30L * 60 * 1000

    enum class Verdict {
        /** Row 1: not stopped; today's rules go on. */
        NOT_STOPPED,

        /** Row 2: the stopped state could not be read. */
        STOPPED_UNKNOWN,

        /** Rows 3 and 8: the user (or a cause we cannot place, which counts as the user) stopped it. */
        STOPPED_BY_USER,

        /** Row 4: the exit record could not be read or found. */
        STOPPED_CAUSE_UNKNOWN,

        /** Row 6: the flag was not set when the app died; someone stopped the dead app. */
        STOPPED_AFTER_KILL,

        /** Rows 5, 7, 9, 11: the phone closed it; bring it back. */
        RETURN_AFTER_OEM,

        /** Row 10: the phone closed it again and again; stop returning for today and tell the user. */
        CAP_DAY,
    }

    /**
     * [stoppedAtDeath] read about 2 s after the death, [stoppedNow] at the decision (null = unreadable). [exit] null with [exitReadable]
     * false is "could not read", with true is "no record found"; both are row 4. [newerExitIsUser]: a user stop is recorded after the death.
     */
    data class Input(
        val stoppedAtDeath: Boolean?,
        val stoppedNow: Boolean?,
        val exit: ExitCause?,
        val exitReadable: Boolean,
        val newerExitIsUser: Boolean,
        val phoneReturnsLast24h: Int,
    )

    fun verdict(input: Input): Verdict {
        when (input.stoppedNow) {
            false -> return Verdict.NOT_STOPPED
            null -> return Verdict.STOPPED_UNKNOWN
            true -> Unit
        }
        val exit = input.exit ?: return Verdict.STOPPED_CAUSE_UNKNOWN
        if (!OemKillText.isPhoneCause(exit)) return Verdict.STOPPED_BY_USER
        // Row 7 with a plain memory kill: the flag at the death could not be read and nothing names the phone, so it is not proven to be one.
        if (input.stoppedAtDeath == null && exit is OemKillText.ExitCause.Memory && exit.maker == null) return Verdict.STOPPED_UNKNOWN
        return when {
            input.stoppedAtDeath == false -> Verdict.STOPPED_AFTER_KILL
            input.newerExitIsUser -> Verdict.STOPPED_BY_USER
            input.phoneReturnsLast24h >= MAX_RETURNS_PER_DAY -> Verdict.CAP_DAY
            else -> Verdict.RETURN_AFTER_OEM
        }
    }

    /** The wait before the first look: [baseMs] doubled for each bounce in a row, at most 30 minutes. */
    fun firstWaitMs(bounceStreak: Int, baseMs: Long): Long {
        var wait = baseMs
        repeat(bounceStreak.coerceIn(0, 16)) { wait = minOf(wait * 2, MAX_FIRST_WAIT_MS) }
        return minOf(wait, MAX_FIRST_WAIT_MS)
    }

    /** The streak after a death [sinceLastReturnMs] after our last return (null = never returned): within 10 minutes it grows, else it resets. */
    fun bounceStreak(previousStreak: Int, sinceLastReturnMs: Long?): Int =
        if (sinceLastReturnMs != null && sinceLastReturnMs in 0 until BOUNCE_WINDOW_MS) previousStreak + 1 else 0

    /** The stamps that fall inside the rolling 24 hours ending at [nowMs]. A stamp from the future (clock moved) is not counted. */
    fun countInWindow(stampsMs: List<Long>, nowMs: Long): Int = stampsMs.count { nowMs - it in 0 until WINDOW_MS }
}
