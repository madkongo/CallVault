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
import com.baba.callvault.utils.safelog.templates.LibraryLines

/**
 * Tells the user how an un-merge ended when the screen that started it was already gone (BabApps #582). The work runs to the end
 * without its screen, so its result has nobody to receive it: this puts the same words the dialog would have shown into a toast,
 * and writes one always-on line. Never throws.
 */
object UnMergeUnseen {

    /** The words for [failure], or for success when it is null: the dialog's own strings, never new ones. */
    @StringRes
    fun messageFor(failure: MergeFailure?): Int = failure?.messageRes() ?: R.string.unmerge_progress_done

    fun tell(context: Context, failure: MergeFailure?) {
        CallEndLog.record(context, SafeLine.of(LibraryLines.UNMERGE_UNSEEN_RESULT, Arg.flag(failure == null)))
        runCatching {
            val text = LocalizedContext.of(context).getString(messageFor(failure))
            Handler(Looper.getMainLooper()).post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
        }
    }
}
