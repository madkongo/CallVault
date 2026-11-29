/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import androidx.annotation.StringRes
import com.baba.callvault.R
import com.baba.callvault.data.settings.DeletingSettings

/** The Settings row's own label for a stored key, so the Home card names what the user sees; a key with no row here falls back to its id. */
internal object SettingLabels {

    @StringRes
    fun of(key: String): Int? = when (key) {
        DeletingSettings.RETENTION_LOCAL -> R.string.g09_import_name_keep_local
        DeletingSettings.RETENTION_DRIVE -> R.string.g09_import_name_keep_drive
        DeletingSettings.STORAGE_CAP -> R.string.g09_import_name_space_limit
        DeletingSettings.MIN_DURATION -> R.string.g09_import_name_min_length
        "auto_record_incoming" -> R.string.settings_auto_record_incoming
        "auto_record_outgoing" -> R.string.settings_auto_record_outgoing
        "audio_source" -> R.string.settings_audio_source
        "audio_codec" -> R.string.settings_audio_codec
        "audio_bitrate" -> R.string.settings_audio_bitrate
        else -> null
    }
}
