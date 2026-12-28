/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RecorderLines

/**
 * What the recorder says about a carrier capture that went wrong, from the typed fields of its capture-health answer (BabApps #701): that it opened none
 * and why, or that its scrcpy stream ended by itself. Each is one line in the decisions file, at the call's end.
 */
internal object CaptureEvidence {
    private val TOLD = setOf(RecorderLines.CAPTURE_NOT_OPENED, RecorderLines.CAPTURE_NOT_OPENED_AFTER_DIRECT, RecorderLines.STREAM_ENDED_EARLY)

    fun tell(context: Context?, lines: List<SafeLine>?) {
        if (context == null) return
        // The answer may carry a previous capture's text too; one of each kind is this call's.
        lines.orEmpty().filter { it.template in TOLD }.distinctBy { it.template }.forEach { CallEndLog.decision(context, it) }
    }
}
