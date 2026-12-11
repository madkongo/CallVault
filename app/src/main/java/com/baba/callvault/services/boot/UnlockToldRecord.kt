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
 * What the missed-before-unlock notice (4743) last said, kept past a reboot (BabApps N2-019 r3, LEFT-1). Android clears every notification at a
 * reboot, while the calls it told are marked as seen and Home will not raise them again: a reboot before the user looked would lose them for good.
 * The record lets the next boot say it again, once ([reposted]), or carry its calls into that boot's own notice.
 *
 * Two numbers, a flag and two boots' wall times: no call, number or name. Written with `commit()`: off the main thread only.
 */
internal object UnlockToldRecord {
    private const val FILE = "cv_unlock_told_notice"
    private const val KEY_BOOT = "boot_wall_ms"
    private const val KEY_TOTAL = "total"
    private const val KEY_CAPPED = "capped"
    private const val KEY_REPOSTED = "reposted"
    private const val KEY_ABOUT = "about_boot_wall_ms"
    private const val KEY_POSTED_AT = "posted_at_wall_ms"

    /**
     * [bootWallMs] is the boot that POSTED the notice now on screen (a retry in a later boot writes the later boot, never the window's); [aboutBootWallMs]
     * is the restart whose calls it tells (the same boot, or an earlier one: then the notice is worded with that restart's date); [total] is the count
     * of that restart's calls only: an earlier restart's total is never added into a newer one's.
     */
    data class Record(val bootWallMs: Long, val total: Int, val capped: Boolean, val reposted: Boolean, val aboutBootWallMs: Long = bootWallMs, val postedAtWallMs: Long = 0L)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    @androidx.annotation.WorkerThread
    fun read(context: Context): Record? {
        val p = prefs(context)
        val boot = p.getLong(KEY_BOOT, 0L)
        val total = p.getInt(KEY_TOTAL, 0)
        if (boot <= 0L || total <= 0) return null
        return Record(boot, total, p.getBoolean(KEY_CAPPED, false), p.getBoolean(KEY_REPOSTED, false), p.getLong(KEY_ABOUT, 0L).takeIf { it > 0L } ?: boot, p.getLong(KEY_POSTED_AT, 0L))
    }

    /** True when the record is on disk. */
    @androidx.annotation.WorkerThread
    fun write(context: Context, record: Record): Boolean = prefs(context).edit()
        .putLong(KEY_BOOT, record.bootWallMs).putInt(KEY_TOTAL, record.total).putBoolean(KEY_CAPPED, record.capped).putBoolean(KEY_REPOSTED, record.reposted).putLong(KEY_ABOUT, record.aboutBootWallMs).putLong(KEY_POSTED_AT, record.postedAtWallMs)
        .commit()

    @androidx.annotation.WorkerThread
    fun clear(context: Context) {
        prefs(context).edit().clear().commit()
    }
}
