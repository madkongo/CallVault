/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.trash

import android.content.Context

/**
 * PART C owns this file. [TrashSettings] over AppPreferences (part C adds the two keys there, with their export, the
 * DeletingSettings stricter-import rows, the logged-setting entries and the SettingDecisionsTest rows).
 */
class PreferencesTrashSettings(private val context: Context) : TrashSettings {

    override fun keepDays(): Int = throw NotImplementedError("#539 part C: PreferencesTrashSettings.keepDays")

    override fun setKeepDays(days: Int): Unit = throw NotImplementedError("#539 part C: PreferencesTrashSettings.setKeepDays")

    override fun deleteDefault(): DeleteDefault = throw NotImplementedError("#539 part C: PreferencesTrashSettings.deleteDefault")

    override fun setDeleteDefault(value: DeleteDefault): Unit =
        throw NotImplementedError("#539 part C: PreferencesTrashSettings.setDeleteDefault")
}
