/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import android.provider.Settings
import com.baba.callvault.system.diagnostics.CallWords
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines

/**
 * "The first call since the phone booted" (BabApps #410, G9): some Pixels (Tensor and older) record the first call after a
 * reboot as all zeros, and the verdict of a silent call should say it was that one. Judged on Android's own boot counter
 * against the boot at which CallVault last saw a call; nothing stored (a fresh install) or an unreadable counter is unknown,
 * never claimed. No pre-warm is attempted (research only, see the report).
 */
object BootCallMarker {

    const val NONE = -1
    private const val PREFS = "boot_call_marker"
    private const val KEY_BOOT_COUNT = "last_call_boot_count"

    fun isFirstSinceBoot(storedBootCount: Int, currentBootCount: Int): Boolean =
        storedBootCount != NONE && currentBootCount != NONE && storedBootCount != currentBootCount

    /** The words for the always-on verdict line. */
    fun line(first: Boolean?, uptimeMs: Long): SafeLine = SafeLine.of(
        CallLines.BOOT_LINE,
        first?.let { Arg.flag(it) } ?: CallWords.word(CallLines.WORD_UNKNOWN),
        if (uptimeMs >= 0) Arg.count((uptimeMs / 60_000L).toInt()) else CallWords.word(CallLines.WORD_UNKNOWN),
    )

    /**
     * Notes that a call is starting now and says whether it is the first one of this boot (null when that is not known).
     * Disk and settings reads: never on the main thread. The stored boot count is a hint, so `apply()` is enough.
     */
    fun noteCall(context: Context): Boolean? {
        val current = runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, NONE) }.getOrDefault(NONE)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getInt(KEY_BOOT_COUNT, NONE)
        if (current != NONE) prefs.edit().putInt(KEY_BOOT_COUNT, current).apply()
        return if (stored == NONE || current == NONE) null else isFirstSinceBoot(stored, current)
    }
}
