/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.content.Context

/**
 * The newest CallVault that ever opened the data (G17-C, design W3-G17 §14.1): the version the "newer data" card names. Written at
 * app start, on IO, only when [SchemaGuard] says the data is usable, and only by a HIGHER version code than the one stored, so an
 * older build never lowers it. A display hint only: when it is absent the card uses its wording with no version.
 */
object LastRunVersion {
    private const val PREFS = "schema_guard"
    private const val KEY_CODE = "last_run_version_code"
    private const val KEY_NAME = "last_run_version_name"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** One read and, only for a higher code, one write. Synchronized so two starts in one process never interleave. */
    @Synchronized
    fun recordIfNewer(context: Context, code: Long, name: String) {
        val p = prefs(context)
        if (p.contains(KEY_CODE) && p.getLong(KEY_CODE, 0L) >= code) return
        p.edit().putLong(KEY_CODE, code).putString(KEY_NAME, name).apply()
    }

    fun name(context: Context): String? = prefs(context).getString(KEY_NAME, null)?.takeIf { it.isNotBlank() }
}
