/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.content.Context
import android.provider.Settings

/**
 * Android 16 sends BOOT_COMPLETED on the first launch after a force-stop, with no reboot (e1-g03b). The post-boot call-monitor window
 * must open only on a real boot: the boot count (Settings.Global.BOOT_COUNT) tells. Device diversity: a count that cannot be read, or
 * no count stored yet, is NOT a repeat, so those phones behave exactly as before.
 */
object RepeatedBootBroadcast {
    const val NONE = -1
    private const val PREFS = "boot_window_gate"
    private const val KEY_BOOT_COUNT = "last_boot_completed_count"
    private const val KEY_QUICKBOOT_COUNT = "last_quickboot_count"

    /** True only when both counts are known and equal: this boot already got its window. */
    fun isRepeat(storedCount: Int, currentCount: Int): Boolean = storedCount != NONE && currentCount != NONE && storedCount == currentCount

    /** Whether BOOT_COMPLETED of THIS boot has been noted already (read only; both counts known and equal). */
    fun seenThisBoot(context: Context): Boolean {
        val current = runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, NONE) }.getOrDefault(NONE)
        return isRepeat(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_BOOT_COUNT, NONE), current)
    }

    /**
     * QUICKBOOT_POWERON is not a protected broadcast: any app can send it (security review 2.5.2, L3). It is acted on only while this
     * boot's own boot handling has not run yet: true (ignore it) when BOOT_COMPLETED of this boot was noted, or a QUICKBOOT_POWERON of
     * this boot was already accepted. The one accepted is remembered, so a second one, real or not, does nothing.
     *
     * An unreadable boot count is not a repeat (the uptime window alone decides, as before): the system's BOOT_COMPLETED still comes on
     * every phone and is the boot path that counts, so this broadcast is only ever an early extra.
     */
    fun noteQuickBootAndIsRepeat(context: Context): Boolean {
        val current = runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, NONE) }.getOrDefault(NONE)
        if (current == NONE) return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (isRepeat(prefs.getInt(KEY_BOOT_COUNT, NONE), current) || isRepeat(prefs.getInt(KEY_QUICKBOOT_COUNT, NONE), current)) return true
        prefs.edit().putInt(KEY_QUICKBOOT_COUNT, current).apply()
        return false
    }

    /**
     * Reads the current boot count, remembers it, and says whether this BOOT_COMPLETED repeats one already handled. A tiny prefs file
     * and one settings read, the same cost class as the receiver's other first reads; the write is applied in the background.
     */
    fun noteAndIsRepeat(context: Context): Boolean {
        val current = runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, NONE) }.getOrDefault(NONE)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getInt(KEY_BOOT_COUNT, NONE)
        if (current != NONE) prefs.edit().putInt(KEY_BOOT_COUNT, current).apply()
        return isRepeat(stored, current)
    }
}
