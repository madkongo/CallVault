/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import com.baba.callvault.data.AppPreferences.AfterCallUnanswered
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy

/** What the one explanation line says. */
internal sealed interface WaitExplain {
    data class Keep(val hours: Int) : WaitExplain
    data class Delete(val hours: Int) : WaitExplain
    data object Waits : WaitExplain
    data object Frozen : WaitExplain
}

/** A row's "Decided in". */
internal sealed interface WaitLeft {
    data object Waits : WaitLeft
    data object Soon : WaitLeft
    data class Minutes(val n: Int) : WaitLeft
    data class Hours(val n: Int) : WaitLeft
    data class Days(val n: Int) : WaitLeft
}

/**
 * The timeout as the screen states it. Pure. It reads the same [AfterCallPolicy.Effective] the unanswered check acts on, and the
 * same start rules ([AfterCallPolicy.unansweredAction]): Keep counts from the hold, Delete from the later of the first showing and a
 * stricter setting, and a question never shown is kept at the check's usual time. Starred or noted calls are kept even under Delete,
 * which is why a row says "Decided in", never "Deleted in". The wall clock only: this is a label, the check keeps its own clocks.
 */
internal object WaitlistTiming {

    private const val MINUTE_MS = 60_000L
    private const val HOUR_MS = 60 * MINUTE_MS
    private const val DAY_MS = 24 * HOUR_MS

    /** Below this many hours left, a row counts in hours; from it, in days. */
    private const val HOURS_UP_TO = 48

    fun explain(eff: AfterCallPolicy.Effective, frozen: Boolean): WaitExplain = when {
        frozen -> WaitExplain.Frozen
        eff.choice == AfterCallUnanswered.WAIT -> WaitExplain.Waits
        eff.choice == AfterCallUnanswered.DELETE_AFTER_24H -> WaitExplain.Delete(eff.hours)
        else -> WaitExplain.Keep(eff.hours)
    }

    fun decideAtMs(eff: AfterCallPolicy.Effective, frozen: Boolean, askedAt: Long, shownAt: Long, shownHwm: Long, sinceMs: Long, now: Long): Long? {
        if (frozen || eff.choice == AfterCallUnanswered.WAIT) return null
        val asked = minOf(askedAt, now)
        if (eff.choice != AfterCallUnanswered.DELETE_AFTER_24H) return asked + eff.delayMs
        val start = if (AfterCallPolicy.validShownAt(shownAt, askedAt, shownHwm, now)) maxOf(shownAt, sinceMs) else asked
        return start + eff.delayMs
    }

    fun left(decideAtMs: Long?, now: Long): WaitLeft {
        val at = decideAtMs ?: return WaitLeft.Waits
        val left = at - now
        return when {
            left <= 0L -> WaitLeft.Soon
            left < HOUR_MS -> WaitLeft.Minutes(((left + MINUTE_MS - 1) / MINUTE_MS).toInt())
            left < HOURS_UP_TO * HOUR_MS -> WaitLeft.Hours((left / HOUR_MS).toInt())
            else -> WaitLeft.Days((left / DAY_MS).toInt())
        }
    }
}
