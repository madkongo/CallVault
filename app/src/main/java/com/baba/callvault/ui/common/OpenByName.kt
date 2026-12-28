/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.common

import android.content.Context
import android.widget.Toast
import com.baba.callvault.R
import com.baba.callvault.data.merge.MergeGuard

/**
 * BabApps #582 D17 (N2): a recording asked for by name from outside the list (the share target's Open, a stale notification or link)
 * is not opened while a merge or un-merge holds it, a pending merge output included (its name is in P until CATALOGUED). A note typed
 * there could be lost when the run retires the call or rolls the output back. The person is told with the held words; the line is
 * `HELD_SKIPPED(OPEN)`. An unreadable P holds every name, so nothing opens until it can be read.
 */
internal object OpenByName {

    /** True when [name] may be opened now. Called on the main thread, from the screen that would open it. */
    suspend fun mayOpen(context: Context, name: String): Boolean {
        if (!MergeGuard.refuse(context, name, MergeGuard.Act.OPEN)) return true
        Toast.makeText(context, R.string.merge_failed_unmerge_running, Toast.LENGTH_LONG).show()
        return false
    }
}
