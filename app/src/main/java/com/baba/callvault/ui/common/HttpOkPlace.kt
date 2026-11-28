/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import androidx.annotation.StringRes
import com.baba.callvault.R

/**
 * Where the http OK for the custom server is given (W3-G13 §16.5; general r1 M1), named with the screens' own labels, so the
 * notice and the row say the real path in the user's language and never drift from what the screens are called.
 */
object HttpOkPlace {

    /** Settings → Transcription and summaries → Where to transcribe → Custom (advanced). */
    @StringRes
    val STEPS: List<Int> = listOf(
        R.string.general_settings,
        R.string.settings_group_transcription_and_summaries,
        R.string.transcription_where_title,
        R.string.transcription_where_custom,
    )

    fun path(label: (Int) -> String): String = STEPS.joinToString(SEPARATOR) { label(it) }

    private const val SEPARATOR = " → "
}
