/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.annotation.StringRes
import com.baba.callvault.R
import com.baba.callvault.data.merge.MergeFailure
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines

/**
 * Tells the user how an un-merge ended when the screen that started it was already gone (BabApps #582). The work runs to the end
 * without its screen, so its result has nobody to receive it: this puts the same words the dialog would have shown into a toast,
 * and writes one always-on line. Never throws.
 */
object UnMergeUnseen {

    fun tell(context: Context, failure: MergeFailure?, count: Int) {
        CallEndLog.record(context, SafeLine.of(UnMergeLines.UNSEEN_RESULT, Arg.flag(failure == null)))
        runCatching {
            val local = LocalizedContext.of(context)
            val text = if (failure == null) local.resources.getQuantityString(R.plurals.created_parts,count,count)
                else creationFailure(local,failure,true)
            Handler(Looper.getMainLooper()).post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
        }
    }
}
