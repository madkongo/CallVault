/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import android.content.Context
import android.os.Build
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What the per-start check did with one unreadable key; a closed word for the line. */
enum class ReadAs { READING_WRITTEN_BACK, READING_NOT_WRITTEN, FALLBACK }

/**
 * Once per process (G09-A H1, design 3.4): names every unreadable stored setting in one typed line each (key id and closed words
 * only), writes an unambiguous reading of a NON-deleting key back in the reader's own type (W1), and opens the freeze window
 * for a filter that was already unreadable when the app was updated. Off the main thread except the write-back itself.
 */
object StoredSettingsStart {

    suspend fun run(context: Context) {
        val prefs = AppPreferences(context)
        val raw = prefs.rawValues()
        val unreadable = StoredSettingsCheck.list(raw, Build.VERSION.SDK_INT)
        for (item in unreadable) {
            val writable = item.reading != null && !item.deleting
            val written = writable && writeBack(prefs, item)
            val readAs = when {
                written -> ReadAs.READING_WRITTEN_BACK
                item.reading != null && !item.deleting -> ReadAs.READING_NOT_WRITTEN
                else -> ReadAs.FALLBACK
            }
            CallEndLog.record(
                context,
                SafeLine.of(LibraryLines.SETTINGS_UNREADABLE_KEY, Arg.key(item.key), Arg.code(item.stored), Arg.code(readAs), Arg.flag(readAs == ReadAs.FALLBACK)),
            )
        }
        openWindowForUpgradedFilter(context, prefs)
    }

    /**
     * Main.immediate: writes only while the stored value is still the one the check SAW ([StoredSettingsCheck.Unreadable.shown]),
     * so a user's tap between the check and the write is never overwritten by the older reading. (Comparing with a value read
     * inside the hop would compare the value with itself.)
     */
    internal suspend fun writeBack(prefs: AppPreferences, item: StoredSettingsCheck.Unreadable): Boolean =
        runCatchingSuspend {
            withContext(Dispatchers.Main.immediate) { prefs.writeBackIfUnchanged(item.key, item.shown, item.reading!!) }
        }.getOrDefault(false)

    /** 2.5.1 data carried over an upgrade: the filter is already unreadable, so the window opens at the update time, once. */
    private fun openWindowForUpgradedFilter(context: Context, prefs: AppPreferences) {
        val raw = prefs.rawValues()
        val units = DistributionFreeze.unknownUnits(raw)
        if (units.isEmpty() || raw.containsKey(DistributionFreeze.SINCE)) return
        prefs.openFreezeWindowAtUpdate(units)
        CallEndLog.record(context, SafeLine.of(LibraryLines.FREEZE_WINDOW_OPENED, Arg.count(units.size)))
    }
}
