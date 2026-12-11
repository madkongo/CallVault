/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import android.content.Context
import android.text.format.Formatter
import com.baba.callvault.R
import com.baba.callvault.data.settings.DeletingSettings

/**
 * One line of the "settings that delete recordings" list, in the same words for the Settings import dialog and the
 * new-phone card (G09-A, design §2.3): `<setting>: <now> → <file>`. Values are bare numbers; the unit is in the name, so no
 * sentence is built from a number and a noun.
 */
internal fun deletingLineText(context: Context, line: DeletingSettings.Line): String {
    if (line.id == DeletingSettings.Id.ASK_AND_DELETE) return context.getString(R.string.g09_import_pair_line)
    val name = context.getString(
        when (line.id) {
            DeletingSettings.Id.KEEP_LOCAL -> R.string.g09_import_name_keep_local
            DeletingSettings.Id.KEEP_DRIVE -> R.string.g09_import_name_keep_drive
            DeletingSettings.Id.SPACE_LIMIT -> R.string.g09_import_name_space_limit
            DeletingSettings.Id.TRASH_KEEP -> R.string.trash_keep_label
            DeletingSettings.Id.TRASH_DELETE_DEFAULT -> R.string.trash_delete_default_label
            else -> R.string.g09_import_name_min_length
        },
    )
    if (line.id == DeletingSettings.Id.TRASH_DELETE_DEFAULT) {
        return "$name: ${deleteDefaultText(context, line.from)} → ${deleteDefaultText(context, line.to)}"
    }
    return "$name: ${valueText(context, line.id, line.from)} → ${valueText(context, line.id, line.to)}"
}

private fun valueText(context: Context, id: DeletingSettings.Id, value: Any?): String {
    val number = when (value) { is Int -> value.toLong(); is Long -> value; else -> null }
    if (number == null) return context.getString(R.string.g09_import_unreadable_value)
    return when {
        id == DeletingSettings.Id.TRASH_KEEP -> if (number <= 0L) context.getString(R.string.trash_keep_off) else number.toString()
        id == DeletingSettings.Id.SPACE_LIMIT -> if (number <= 0L) context.getString(R.string.storage_cap_off) else Formatter.formatShortFileSize(context, number)
        number <= 0L -> context.getString(if (id == DeletingSettings.Id.MIN_LENGTH) R.string.min_duration_off else R.string.retention_keep_forever)
        else -> number.toString()
    }
}

/** #539 "When I delete": the row's own words; a value this build does not know reads as unreadable, never as a guess. */
private fun deleteDefaultText(context: Context, value: Any?): String {
    val key = value as? String ?: return context.getString(R.string.g09_import_unreadable_value)
    val res = when (key) {
        com.baba.callvault.data.trash.DeleteDefault.ASK.key -> R.string.trash_delete_default_ask
        com.baba.callvault.data.trash.DeleteDefault.TRASH.key -> R.string.trash_delete_default_trash
        com.baba.callvault.data.trash.DeleteDefault.PERMANENT.key -> R.string.trash_delete_default_permanent
        else -> R.string.g09_import_unreadable_value
    }
    return context.getString(res)
}
