/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import android.content.Context
import com.baba.callvault.data.ChannelMap

/**
 * Which capture channel is the user's own side, from the learned channel map (BabApps #432). A carrier call's channel order is the
 * OEM's choice, so it is only known once the app has learned it; unknown is null, and null makes the wording say only that one side
 * is gone. An app call's near side is channel 0 by construction and never consults this.
 */
object NearChannel {
    fun of(map: ChannelMap): Int? = when (map) {
        ChannelMap.A_IS_FAR -> 1
        ChannelMap.B_IS_FAR -> 0
        ChannelMap.UNKNOWN -> null
    }

    /** The near channel and where it came from: "override" (the user's own setting), "learned" (what the last call worked out) or "unknown". */
    fun resolve(context: Context, overrideKey: String?): Pair<Int?, String> {
        val override = ChannelMap.fromKey(overrideKey)
        if (override != ChannelMap.UNKNOWN) return of(override) to "override"
        val learned = ChannelMapCache.read(context)
        return of(learned) to if (learned == ChannelMap.UNKNOWN) "unknown" else "learned"
    }
}

/**
 * The channel map the last call learned, kept where the end of a call can read it without the transcript database (that read is
 * suspend and Room-backed). Every call that works the map out overwrites it, including with UNKNOWN, so a map that is no longer trusted
 * is not kept; a phone that has learned nothing reads UNKNOWN.
 */
object ChannelMapCache {
    private const val FILE = "cv_channel_map_cache"
    private const val KEY = "map"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun read(context: Context): ChannelMap = ChannelMap.fromKey(prefs(context).getString(KEY, null))

    fun write(context: Context, map: ChannelMap) {
        prefs(context).edit().putString(KEY, map.key).apply()
    }

    /** The user's own override beats what was learned. */
    fun resolve(context: Context, overrideKey: String?): ChannelMap =
        ChannelMap.fromKey(overrideKey).takeIf { it != ChannelMap.UNKNOWN } ?: read(context)

    internal fun forgetForTest(context: Context) {
        prefs(context).edit().clear().commit()
    }
}
