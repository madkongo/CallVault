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
import com.baba.callvault.data.merge.MergeScratch
import com.baba.callvault.system.LocalizedContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object UnMergeResume {
    suspend fun sweepLeftovers(context: Context) {
        // An old work directory can hold the only remaining copy. Refresh discovery without deleting it.
        MergeScratch.changes.value += 1
    }

    suspend fun run(context: Context) {
        if (withContext(Dispatchers.IO) { RunStop.startup(context) }) android.os.Handler(android.os.Looper.getMainLooper()).post {
            Toast.makeText(context,LocalizedContext.of(context).getString(R.string.run_interrupted),Toast.LENGTH_LONG).show()
        }
    }
}
