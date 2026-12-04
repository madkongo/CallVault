/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.summary

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.baba.callvault.utils.DurablePrefs

/**
 * How many times a recording's summary store failed AFTER its generation (review G10-D r2, G2-M1). Kept per recording NAME,
 * not per work id, so a kick's REPLACE (a new id) cannot reset it: a store that keeps failing (a full disk, a failing write)
 * never re-runs a multi-minute generation for ever. Reset only by a stored summary, the user's own Summarise tap, or the recording's delete, merge or rename.
 */
@DurablePrefs(offMain = "SummaryWorker.doWork, SummaryScheduler.requestAcquired/runNow's callers, and TranscriptCascade / TranscriptRekey (which switch to Dispatchers.IO) run off the main thread")
object SummaryStoreFailures {

    private const val FILE = "cv_summary_store_failures"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Counts one failure for [displayName] and returns the count so far. Committed. */
    fun record(context: Context, displayName: String): Int {
        val p = prefs(context)
        val n = p.getInt(displayName, 0) + 1
        p.edit().putInt(displayName, n).commit()
        return n
    }

    fun clear(context: Context, names: Collection<String>) {
        val p = prefs(context)
        if (names.none(p::contains)) return
        val edit = p.edit()
        names.forEach(edit::remove)
        edit.commit()
    }

    @VisibleForTesting
    internal fun clearForTest(context: Context) { prefs(context).edit().clear().commit() }
}
