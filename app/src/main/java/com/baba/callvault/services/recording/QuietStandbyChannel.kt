/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.NotificationManager
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines

/**
 * Which channel the standby of a rule-skipped call posts on (#375; G03 design note §3.4).
 *
 * The quiet channel ([RecordingNotificationHelper.CHANNEL_ID_QUIET], IMPORTANCE_LOW) gives no heads-up. When the user
 * has blocked it, or it could not be created, the notice goes to the recording channel instead: the heads-up comes back,
 * but the Record action survives, which is the part the user cannot do without (brief correction B5).
 */
object QuietStandbyChannel {

    data class Choice(val channelId: String, val line: SafeLine?)

    /** r2 LOW: the fallback line once per standby (keyed by the call's metadata), not on every rebuild of the notice. */
    class LineOnce {
        private var last: Any? = Unset
        @Synchronized fun shouldLog(key: Any?): Boolean {
            if (last == key) return false
            last = key
            return true
        }
        private object Unset
    }

    /** @param quietImportance the quiet channel's importance, or null when it does not exist or cannot be read. */
    fun choose(quietImportance: Int?): Choice = when {
        quietImportance == null ->
            Choice(RecordingNotificationHelper.CHANNEL_ID_SERVICE, SafeLine.of(CallLines.QUIET_STANDBY_MISSING))
        quietImportance == NotificationManager.IMPORTANCE_NONE ->
            Choice(RecordingNotificationHelper.CHANNEL_ID_SERVICE, SafeLine.of(CallLines.QUIET_STANDBY_BLOCKED))
        else -> Choice(RecordingNotificationHelper.CHANNEL_ID_QUIET, null)
    }
}
