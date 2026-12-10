/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context
import com.baba.callvault.data.AppPreferences

/**
 * [TrashSettings] over AppPreferences (#539 part C). An unreadable or unknown stored keep time reads as 30 days, never as Off
 * (Off makes every delete permanent); an unknown "When I delete" reads as Ask. Reads go to SharedPreferences' in-memory map.
 */
class PreferencesTrashSettings(context: Context) : TrashSettings {

    private val prefs = AppPreferences(context.applicationContext)

    override fun keepDays(): Int = prefs.getTrashKeepDays()

    /** Only a [TrashSettings.KEEP_CHOICES] value; anything else is a caller bug and throws IllegalArgumentException. */
    override fun setKeepDays(days: Int) = prefs.setTrashKeepDays(days)

    override fun deleteDefault(): DeleteDefault = prefs.getDeleteDefault()

    override fun setDeleteDefault(value: DeleteDefault) = prefs.setDeleteDefault(value)
}
