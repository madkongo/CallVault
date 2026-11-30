/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import android.text.format.DateUtils
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem

/**
 * One wording for a recording's date on every list, dialog and header: the locale's own, with its digits.
 * The ISO `displayDate` is the name's claim in Latin digits and stays only the last resort (G11-B, O2).
 */
object RecordingWhen {

    private const val FLAGS = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or
        DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_ABBREV_MONTH

    /** The call start, else the file's time; null when neither is known. */
    fun millisOf(startedAtMillis: Long?, lastModified: Long): Long? =
        startedAtMillis ?: lastModified.takeIf { it > 0L }

    fun label(context: Context, millis: Long): String = DateUtils.formatDateTime(context, millis, FLAGS)

    /** [item]'s date in the user's language; its ISO text only when there is no time at all. */
    fun label(context: Context, item: RecordingItem): String? =
        millisOf(item.startedAtMillis, item.lastModified)?.let { label(context, it) } ?: item.displayDate
}
