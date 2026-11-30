/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import android.os.Build
import com.baba.callvault.data.AppPreferences

/**
 * What the Home card shows and what its buttons write (G09-A H1 + F2). The state is DERIVED from the stored values each time: it
 * needs no flag and is gone exactly when every key reads cleanly and no freeze window waits for an answer. Every button is a
 * user act, so "only undo what we set" holds. Each tap re-reads the stored value; if it changed meanwhile nothing is written.
 */
object SettingsCardActions {

    /** The freeze row: a filter still unreadable, a window that waits for the answer, or a window that cannot be read. */
    sealed interface Freeze {
        data class FilterUnknown(val units: Set<String>) : Freeze
        /** The window's calls start in [sinceMs]..[untilMs] (open-ended while the filter is still unreadable). */
        data class Unreviewed(val sinceMs: Long, val untilMs: Long?) : Freeze
        data object Corrupt : Freeze
    }

    data class State(val unreadable: List<StoredSettingsCheck.Unreadable>, val freeze: Freeze?) {
        val isEmpty: Boolean get() = unreadable.isEmpty() && freeze == null
    }

    fun read(raw: Map<String, *>, sdk: Int): State {
        val units = DistributionFreeze.unknownUnits(raw)
        val freeze = when {
            DistributionFreeze.isCorrupt(raw) -> Freeze.Corrupt
            units.isNotEmpty() -> Freeze.FilterUnknown(units)
            raw[DistributionFreeze.SINCE] is Long && raw[DistributionFreeze.REVIEWED] != true ->
                Freeze.Unreviewed(raw[DistributionFreeze.SINCE] as Long, raw[DistributionFreeze.UNTIL] as? Long)
            else -> null
        }
        return State(StoredSettingsCheck.list(raw, sdk), freeze)
    }

    /** "Use stored value": writes the unambiguous reading in the reader's type, only if the stored value is still the one shown. */
    fun use(prefs: AppPreferences, item: StoredSettingsCheck.Unreadable): Boolean {
        val reading = item.reading ?: return false
        return prefs.writeBackIfUnchanged(item.key, item.shown, reading)
    }

    /**
     * "Keep safe value": writes the value the readers are using right now, in the reader's type, so the effective reading is the
     * same before and after (a deleting key gets its keep-everything value; a recording switch keeps recording). Only a key whose
     * own default is what the reader uses is removed. The stored value is re-read at the tap; a key that is no longer unreadable
     * is left alone.
     */
    fun keep(prefs: AppPreferences, key: String): Boolean {
        val item = StoredSettingsCheck.list(prefs.rawValues(), Build.VERSION.SDK_INT).firstOrNull { it.key == key } ?: return true
        val value = StoredSettingsCheck.valueToKeep(item) ?: return prefs.removeSetting(key)
        return prefs.writeBackIfUnchanged(key, item.shown, value)
    }

    /** "Record everyone": every unreadable filter becomes "record all" and the window is judged, in ONE commit. */
    fun recordEveryone(prefs: AppPreferences): Boolean {
        val units = DistributionFreeze.unknownUnits(prefs.rawValues())
        val values = LinkedHashMap<String, Any>()
        if (DistributionFreeze.UNIT_CONTACT_IN in units) values[ContactFilterRead.modeKey(true)] = AppPreferences.IgnoreContactsMode.NONE.key
        if (DistributionFreeze.UNIT_CONTACT_OUT in units) values[ContactFilterRead.modeKey(false)] = AppPreferences.IgnoreContactsMode.NONE.key
        if (DistributionFreeze.UNIT_APP in units) {
            values[AppFilterRead.PACKAGES_KEY] = emptySet<String>()
            values[AppFilterRead.APPLY_KEY] = false
        }
        return prefs.answerFreezeWindow(values)
    }

    /** "Keep all and resume": the calls recorded while the filter was unreadable are kept; the window is judged. */
    fun keepAll(prefs: AppPreferences): Boolean = prefs.answerFreezeWindow(emptyMap())

    /** A window whose own keys cannot be read is removed, so the user can always lift it (the sweep catches the rest). */
    fun resumeCorrupt(prefs: AppPreferences): Boolean = runCatching { prefs.writeFreezeWindow(DistributionFreeze.clearedWindow()) }.isSuccess
}
