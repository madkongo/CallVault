/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import com.baba.callvault.R
import com.baba.callvault.system.LocalizedContext

/** The words Stop ends with (BabApps #582 D12), in the app's language; null when there is nothing to say (the journal had already ended). */
internal object RunStopText {
    fun of(context: Context, result: RunStop.Result): String? {
        val c = LocalizedContext.of(context)
        return when (result.told) {
            RunStop.Told.UNMERGE_KEPT -> c.getString(R.string.run_stop_unmerge_kept)
            RunStop.Told.UNMERGE_LEFT_UNPROVEN -> c.getString(R.string.run_stop_unmerge_left_unproven, result.leftUnproven)
            RunStop.Told.MERGE_UNDONE -> c.getString(R.string.run_stop_merge_undone)
            RunStop.Told.MERGE_KEPT -> c.getString(R.string.run_stop_merge_kept)
            RunStop.Told.DAMAGED_REMOVED -> null
            RunStop.Told.FAILED, RunStop.Told.BUSY -> c.getString(R.string.run_stop_failed)
            RunStop.Told.GONE -> null
        }
    }
}
