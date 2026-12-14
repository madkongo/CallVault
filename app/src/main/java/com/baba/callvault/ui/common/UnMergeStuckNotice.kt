/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import com.baba.callvault.data.merge.RunJournal
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines

internal object UnMergeStuckNotice {
    const val NOTIFICATION_ID = 4767
    enum class Why { ENDED, GONE }
    fun cancel(context: Context, mergedName: String, why: Why) {
        try {
            NotificationManagerCompat.from(context).cancel(RunJournal.hashOf(mergedName), NOTIFICATION_ID)
            CallEndLog.record(context, SafeLine.of(UnMergeLines.NOTICE_CLEARED, Arg.code(why)))
        } catch (e: Exception) {
            CallEndLog.record(context, SafeLine.of(UnMergeLines.THREW, Arg.count(NOTICE_STEP), Arg.cls(e)))
        }
    }

    private const val NOTICE_STEP = 6
}
