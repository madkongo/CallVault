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
 * How many release checks in a row the install job could not make (#563). Every run of the job is a new worker object, so the count
 * lives in its own small preferences file (like [ReleaseEtagCache]): it grows with each failed check, and starts again at 0 after
 * any answer, at the fifth failure, and at a fresh tap.
 */
class UpdateCheckFailures(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun get(): Int = prefs.getInt(KEY_COUNT, 0)

    /** Keeps [count] with a commit (the caller is the worker's own thread); false when the write was lost. */
    fun set(count: Int): Boolean = prefs.edit().putInt(KEY_COUNT, count).commit()

    private companion object {
        const val FILE = "update_check_failures"
        const val KEY_COUNT = "count"
    }
}
