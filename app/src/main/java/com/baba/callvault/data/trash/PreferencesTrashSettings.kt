/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import androidx.core.content.edit
import com.baba.callvault.data.AppPreferences

/**
 * [TrashSettings] over the app's preferences file (#539 part C). An unreadable or unknown stored keep time reads as 30 days, never
 * as Off (Off makes every delete permanent); an unknown "When I delete" reads as Ask. Reads go to SharedPreferences' in-memory map.
 * The two keys live in [AppPreferences.PREFS_FILE] under the exported ids (AppPreferences.EXPORTABLE_KEYS), so export, import and
 * the schema see them; the accessors sit here, out of AppPreferences (a file with a size ceiling), like AfterCallPrefs.
 */
class PreferencesTrashSettings(context: Context) : TrashSettings {

    private val prefs = context.applicationContext.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE)

    /**
     * Days the trash keeps a delete; 0 = the trash is off. A stored value that is not one of [TrashSettings.KEEP_CHOICES], or not
     * an Int, reads as the default (30): never as Off, because Off makes every delete permanent, the stricter direction. Read
     * directly, not through AppPreferences' getInt, whose unreadable fallback for a deleting key is 0 (right for retention, wrong here).
     */
    override fun keepDays(): Int {
        val fallback = TrashSettings.DEFAULT_KEEP_DAYS
        val stored = try { prefs.getInt(KEY_KEEP_DAYS, fallback) } catch (_: ClassCastException) { fallback }
        return stored.takeIf { it in TrashSettings.KEEP_CHOICES } ?: fallback
    }

    /** Only a [TrashSettings.KEEP_CHOICES] value; anything else is a caller bug and throws IllegalArgumentException. */
    override fun setKeepDays(days: Int) {
        require(days in TrashSettings.KEEP_CHOICES) { "not a keep choice" }
        prefs.edit { putInt(KEY_KEEP_DAYS, days) }
    }

    /** "When I delete": an unknown or unreadable stored value reads as Ask (the dialog asks; nothing is decided for the user). */
    override fun deleteDefault(): DeleteDefault =
        DeleteDefault.fromKey(try { prefs.getString(KEY_DELETE_DEFAULT, null) } catch (_: ClassCastException) { null })

    override fun setDeleteDefault(value: DeleteDefault) = prefs.edit { putString(KEY_DELETE_DEFAULT, value.key) }

    private companion object {
        const val KEY_KEEP_DAYS = "trash_keep_days"
        const val KEY_DELETE_DEFAULT = "delete_default"
    }
}
