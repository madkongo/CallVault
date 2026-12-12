/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context

/**
 * How many runs of the install job in a row ended "paused: no network" (#563). Every run is a new worker object, so the count lives in its
 * own small preferences file (like [UpdateCheckFailures]): it grows with each pause, and starts again at 0 when bytes arrive, when the
 * job gives up, and at a fresh tap.
 *
 * [MAX_PAUSES] matches the consent window (a day). A pause only happens when the job RAN (WorkManager's own network constraint was met)
 * and the phone still read as having no network. Run n costs about 15 s (six attempts, 2 s apart, failing fast) and is queued after
 * WorkManager's linear back-off of 30 s times n, so n runs take about 15 s * n * (n + 2): n = 15 is about an hour, n = 75 about 24 hours
 * (the 75 runs on day one that the review measured). The spacing then is about 38 minutes, so the rate falls from 4 an hour to under 2.
 * A phone that is really offline never reaches it: the constraint holds the job and nothing runs.
 */
class UpdateOfflinePauses(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun get(): Int = prefs.getInt(KEY_COUNT, 0)

    fun set(count: Int) {
        prefs.edit().putInt(KEY_COUNT, count).apply()
    }

    companion object {
        const val MAX_PAUSES = 75
        private const val FILE = "update_offline_pauses"
        private const val KEY_COUNT = "count"
    }
}
