/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context
import com.baba.callvault.data.AppPreferences

/**
 * The install sessions we abandoned on purpose (W3-G17 2.6, repair round 1). Android answers an abandoned committed session with a
 * failure status; [UpdateInstallReceiver] consumes the id here and stays silent, so the abort of an OLD session never clears a
 * newer attempt's pending tag, spinner or watch, and never posts "update failed" after a successful replace.
 *
 * Kept in [AppPreferences] so it survives the process death a replace brings. Bounded: an abandon whose status never arrives
 * (an uncommitted session) leaves an entry that only the next [MAX_IDS] abandons push out.
 */
internal object AbandonedSessions {
    private const val MAX_IDS = 8
    private val lock = Any()

    fun note(context: Context, sessionId: Int) = synchronized(lock) {
        val prefs = AppPreferences(context)
        val kept = read(prefs).filter { it != sessionId } + sessionId
        prefs.setAbandonedUpdateSessions(kept.takeLast(MAX_IDS).joinToString(","))
    }

    /** True, and forgotten, when [sessionId] was abandoned by us. */
    fun consume(context: Context, sessionId: Int): Boolean = synchronized(lock) {
        val prefs = AppPreferences(context)
        val ids = read(prefs)
        if (sessionId !in ids) return false
        prefs.setAbandonedUpdateSessions(ids.filter { it != sessionId }.joinToString(",").ifEmpty { null })
        true
    }

    private fun read(prefs: AppPreferences): List<Int> =
        prefs.getAbandonedUpdateSessions().orEmpty().split(',').mapNotNull { it.toIntOrNull() }
}
