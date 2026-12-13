/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.testing

import android.content.SharedPreferences

/**
 * Preferences whose every `commit()` is refused, as a full disk refuses it: reads see the stored values, and an edit stages its changes
 * on the real editor but never writes them (`apply()` is passed through, as a restore after a refused commit uses it).
 */
class RefusingCommitPrefs(private val real: SharedPreferences) : SharedPreferences by real {
    override fun edit(): SharedPreferences.Editor = Editor(real.edit())

    private class Editor(private val real: SharedPreferences.Editor) : SharedPreferences.Editor by real {
        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { real.putString(key, value) }
        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { real.putStringSet(key, values) }
        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { real.putInt(key, value) }
        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { real.putLong(key, value) }
        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { real.putFloat(key, value) }
        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { real.putBoolean(key, value) }
        override fun remove(key: String?): SharedPreferences.Editor = apply { real.remove(key) }
        override fun clear(): SharedPreferences.Editor = apply { real.clear() }
        override fun commit(): Boolean = false
    }
}
