/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.content.Context

/**
 * The one count of calls missed before the first unlock that has not finished (BabApps N2-019 r2 MEDIUM-1): the window it covers, how many tries
 * it has had, and which calls were already told (their ends). Written before the call log is read and cleared when the count reaches a conclusion, so a
 * read that failed, a notice that could not be seen, a call that could not be judged, a process that died or a provider that hung leaves the
 * window for [BootUnlockGap.retryPending] at the next start of the app. At most one window is kept: a newer count finds an older one first and
 * finishes it (or says why not) before it writes its own.
 *
 * Holds two wall-clock times and two small numbers: no call, number or name. Written with `commit()`, off the main thread (a durable fact).
 */
internal object UnlockCountPending {
    private const val FILE = "cv_unlock_count_pending"
    private const val KEY_BOOT = "boot_wall_ms"
    private const val KEY_UNLOCK = "unlock_wall_ms"
    private const val KEY_ATTEMPT = "attempt"
    private const val KEY_TOLD_ENDS = "told_ends"

    /** [bootWallMs] and [unlockWallMs] are the window as the first count saw it (before its edge margins); [attempt] counts the tries so far. */
    data class Window(val bootWallMs: Long, val unlockWallMs: Long, val attempt: Int, val toldEnds: List<Long> = emptyList())

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** The pending window, or null when there is none (or what is stored is not a whole window). */
    fun read(context: Context): Window? {
        val p = prefs(context)
        val boot = p.getLong(KEY_BOOT, 0L)
        val unlock = p.getLong(KEY_UNLOCK, 0L)
        if (boot <= 0L || unlock <= boot) return null
        return Window(boot, unlock, p.getInt(KEY_ATTEMPT, 0), decodeEnds(p.getString(KEY_TOLD_ENDS, null)))
    }

    /** True when the window is on disk. */
    fun keep(context: Context, window: Window): Boolean = prefs(context).edit()
        .putLong(KEY_BOOT, window.bootWallMs).putLong(KEY_UNLOCK, window.unlockWallMs).putInt(KEY_ATTEMPT, window.attempt).putString(KEY_TOLD_ENDS, window.toldEnds.joinToString(","))
        .commit()

    /** A stored end that is not a number is dropped: the call is then counted again (a duplicate at worst), never lost. */
    private fun decodeEnds(raw: String?): List<Long> = raw.orEmpty().split(',').mapNotNull { it.toLongOrNull() }

    fun clear(context: Context) {
        prefs(context).edit().clear().commit()
    }
}
