/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context

/**
 * "Undecided: nothing is written until the recorder's records can say whose off it was" (BabApps #434, G04-A round 7). Set by the first look after a crash reboot when no record
 * can be read yet; cleared when they can decide. The enable gate reads it as a hold, like a user's off, on EVERY phone shape (a build whose switch read is not redacted would
 * otherwise see only the wish, which is still NONE, and switch it on). A button the user pressed still goes through.
 */
object WdWaiting {
    private const val KEY = "wd_waiting_for_records"
    private const val KEY_BOOT = "wd_waiting_boot"

    private fun boot(context: Context): Int = runCatching { android.provider.Settings.Global.getInt(context.contentResolver, "boot_count", -1) }.getOrDefault(-1)

    /** The longest the hold lasts with nothing readable: then the user is asked (and told), never held silently. Two minutes after the first look of the boot. */
    const val BOUND_MS = 2 * 60 * 1000L
    private const val KEY_SINCE = "wd_waiting_since"

    fun set(context: Context, waiting: Boolean) {
        val p = AdbWriteBlockStore.prefs(context)
        if (waiting) {
            // The clock starts once: a retry that is still waiting keeps the first moment.
            val since = if (isWaiting(context)) p.getLong(KEY_SINCE, android.os.SystemClock.elapsedRealtime()) else android.os.SystemClock.elapsedRealtime()
            p.edit().putBoolean(KEY, true).putInt(KEY_BOOT, boot(context)).putLong(KEY_SINCE, since).commit()
        }
        else if (p.getBoolean(KEY, false)) p.edit().putBoolean(KEY, false).commit()
    }

    /** How long this boot's hold has lasted, or null when not waiting. */
    fun waitedMs(context: Context): Long? =
        if (!isWaiting(context)) null else android.os.SystemClock.elapsedRealtime() - AdbWriteBlockStore.prefs(context).getLong(KEY_SINCE, android.os.SystemClock.elapsedRealtime())

    /** True only in the boot it was set in: a flag from an earlier boot is stale and holds nothing. */
    fun isWaiting(context: Context): Boolean {
        val p = AdbWriteBlockStore.prefs(context)
        return p.getBoolean(KEY, false) && p.getInt(KEY_BOOT, Int.MIN_VALUE) == boot(context)
    }
}
