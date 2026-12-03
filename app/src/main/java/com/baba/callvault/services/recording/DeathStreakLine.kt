/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.integrations.adb.UsbDefaultMode
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.KeepAliveLines

/**
 * W3-G06 §5.1 (G06-D, BabApps #366): the keep-alive relaunches a dead recorder at once, and that stays (a call that starts after a
 * budget trip would wait; VoIP must be armed before the call). What was missing is the cause: one always-on line per STREAK of
 * [STREAK_DEATHS] or more deaths of recorders that lived under [SHORT_LIFE_MS], inside [WINDOW_MS]. It holds nothing back and never
 * touches the relaunch decision.
 *
 * A streak ends when a recorder lives [SHORT_LIFE_MS] or more, or when its deaths are all older than [WINDOW_MS].
 *
 * It also answers [psDumpDue]: the shell-user `ps` dump before a relaunch is taken ONCE per streak (the first relaunch after the [STREAK_DEATHS]th short death),
 * never again until the streak ends. Before the streak is reached (one or two short deaths) it is taken at every relaunch, as it always was. Outside a streak the dump is taken as it always was. An unknown lifetime (a death of a recorder this
 * process never saw arrive) is not counted: UNKNOWN is never a streak.
 *
 * Time is the elapsed-realtime clock, passed in, so a test moves it.
 */
class DeathStreakLine {

    /** The coincident facts the line carries; read lazily, only when a line is due. */
    class Facts(
        val releaseDecision: SafeLine?,
        val usbDefault: UsbDefaultMode,
        val screen: ScreenFact,
    )

    /** Whether the screen changed within [SCREEN_WITHIN_MS] of the death. [NOT_TRACKED] where the keep-alive does not watch the screen (not the built-in mode). */
    enum class ScreenFact { CHANGED, STEADY, NOT_TRACKED }

    private var bornFor: Any? = null
    private var bornAtMs: Long = 0L
    private var hasBirth = false
    private val shortDeaths = ArrayList<Pair<Long, Long>>() // (diedAtMs, lifetimeMs), oldest first
    private var said = false
    private var psTaken = false

    /** A recorder's binder arrived. The same binder arriving again (a repeated hand-over) does not restart its lifetime. */
    @Synchronized
    fun onRecorderUp(binder: Any?, nowMs: Long) {
        if (hasBirth && binder != null && binder === bornFor) return
        bornFor = binder
        bornAtMs = nowMs
        hasBirth = true
    }

    /** The recorder this process held died. The line to say, or null (no streak yet, said already, or an unknown lifetime). */
    @Synchronized
    fun onDeath(nowMs: Long, facts: () -> Facts): SafeLine? {
        prune(nowMs)
        if (!hasBirth) return null
        val life = nowMs - bornAtMs
        hasBirth = false
        bornFor = null
        if (life < 0) return null
        if (life >= SHORT_LIFE_MS) {
            endStreak()
            return null
        }
        shortDeaths.add(nowMs to life)
        if (shortDeaths.size < STREAK_DEATHS || said) return null
        said = true
        val f = facts()
        val decision = f.releaseDecision ?: SafeLine.of(KeepAliveLines.DS_NO_DECISION)
        return SafeLine.of(
            KeepAliveLines.DS_STREAK,
            Arg.count(shortDeaths.size),
            Arg.ms(SHORT_LIFE_MS),
            Arg.list(shortDeaths.map { Arg.ms(it.second) }, ListSep.COMMA),
            Arg.line(decision),
            Arg.code(f.usbDefault),
            Arg.code(f.screen),
        )
    }

    /** True when the `ps` dump before a relaunch should be taken: outside a streak, or the first relaunch of one. */
    @Synchronized
    fun psDumpDue(nowMs: Long): Boolean {
        prune(nowMs)
        return !inStreak() || !psTaken
    }

    /** The dump was taken. Inside a streak it is not taken again; outside one nothing is remembered. */
    @Synchronized
    fun noteDumpTaken(nowMs: Long) {
        prune(nowMs)
        if (inStreak()) psTaken = true
    }

    /** A streak is [STREAK_DEATHS] short deaths inside the window; one or two are not (G06-D r2 L3). Caller holds the monitor. */
    private fun inStreak(): Boolean = shortDeaths.size >= STREAK_DEATHS

    /** Deaths counted in the current streak. */
    @Synchronized
    fun streakDeaths(): Int = shortDeaths.size

    @Synchronized
    fun reset() {
        endStreak()
        hasBirth = false
        bornFor = null
    }

    private fun prune(nowMs: Long) {
        shortDeaths.removeAll { nowMs - it.first > WINDOW_MS }
        if (shortDeaths.isEmpty()) endStreak()
    }

    private fun endStreak() {
        shortDeaths.clear()
        said = false
        psTaken = false
    }

    companion object {
        const val STREAK_DEATHS = 3
        const val SHORT_LIFE_MS = 60_000L
        const val WINDOW_MS = 10 * 60_000L
        const val SCREEN_WITHIN_MS = 2_000L

        /** The one streak of this process. */
        val shared = DeathStreakLine()
    }
}
