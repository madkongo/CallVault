/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import android.content.Context
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines

/**
 * Counts, per phone, the calls whose capture had a channel that was exact zero all call (BabApps #432). A lost side on ONE call is a
 * failure of that call; the same channel dead on every call is structural (a route that never carries that side). The verdict warns
 * either way; this only tells a report which it looks like, by writing one always-on line when the same channel repeats.
 * Keeps the last [KEPT] calls; a best-effort hint, so it is written with apply().
 */
class DeadChannelTally(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun history(): List<Int> =
        prefs.getString(KEY, "").orEmpty().split(',').mapNotNull { it.toIntOrNull() }

    fun historySize(): Int = history().size

    /** Notes one call ([deadChannel] null for a call with no dead channel); a typed line when the same channel is dead on 2 or more of the kept calls. */
    fun noteLine(deadChannel: Int?): SafeLine? {
        val all = (history() + (deadChannel ?: NONE)).takeLast(KEPT)
        prefs.edit().putString(KEY, all.joinToString(",")).apply()
        if (deadChannel == null) return null
        val same = all.count { it == deadChannel }
        if (same < 2) return null
        return SafeLine.of(CallLines.DEAD_CHANNEL_REPEATS, Arg.count(deadChannel), Arg.count(same), Arg.count(all.size))
    }

    /** [noteLine] as text, for the caller that has not moved yet. */
    @LegacyAlwaysOnLine
    fun note(deadChannel: Int?): String? = noteLine(deadChannel)?.render()

    private companion object {
        const val FILE = "cv_dead_channel"
        const val KEY = "history"
        const val KEPT = 10
        const val NONE = -1
    }
}
