/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import com.baba.callvault.ui.common.OptionItem

/**
 * A stored value that is not one of a row's presets is shown as itself (G09-B, design 3.1, N2-023).
 *
 * Before this a stored 45-day period read "Keep forever" and a stored 5-second minimum read "Off" while the app
 * went on deleting by them, because the row fell back to its first or "off" preset. The stored value gets its own
 * option for as long as it is stored, so what the row says is what the reader uses.
 */
internal object StoredOption {

    /** The key a numeric value selects: zero and below read as the off option, every reader treats them as off. */
    fun keyOf(value: Long): String = if (value <= 0L) "0" else value.toString()

    /** [options] with [storedKey] added as [label] when it is not already one of them, in numeric order. */
    fun withStored(options: List<OptionItem>, storedKey: String, label: String): List<OptionItem> {
        if (options.any { it.key == storedKey }) return options
        val own = OptionItem(storedKey, label)
        val number = storedKey.toLongOrNull() ?: return options + own
        val at = options.indexOfFirst { (it.key.toLongOrNull() ?: Long.MIN_VALUE) > number }
        return if (at < 0) options + own else options.take(at) + own + options.drop(at)
    }

    /** The option for [key]; never the first preset by default. [options] must hold [key] (use [withStored] first). */
    fun selected(options: List<OptionItem>, key: String): OptionItem =
        options.firstOrNull { it.key == key } ?: OptionItem(key, key)
}
