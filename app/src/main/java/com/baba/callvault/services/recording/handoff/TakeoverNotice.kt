/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

import android.content.Context
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.BoundedResult
import com.baba.callvault.services.recording.RecordingNotificationHelper

/**
 * The notice that tells the user a recording has a gap (G02-D2, BabApps #400, r3 H3): "A gap of N s: that part of the call is not in the file", or, for a
 * call that ended before the both-sides check passed, "... and the rest could not be checked". Posted ONCE per call, at the END of the call, by the call-end
 * code, for every gap the file holds ([com.baba.callvault.services.recording.verdict.GapStatement]); a takeover turns today's loud early end into a partial
 * success, and a partial success the user is not told about is a file that looks complete and is not. Silent (no sound, no vibration). When it cannot be
 * shown (notifications blocked), the caller says so in the always-on log and the Home card still states it (same text, in the app).
 */
object TakeoverNotice {
    /** The seconds shown: the gap rounded UP to a whole second, at least 1 (a gap is never shown as "0 s"). */
    fun seconds(gapMs: Long): Int = com.baba.callvault.services.recording.verdict.GapStatement.secondsOf(gapMs)

    /** Posting seam for tests. True when the notice was shown. */
    @androidx.annotation.VisibleForTesting
    internal var poster: (Context, Int, Boolean) -> Boolean = { context, seconds, unchecked -> RecordingNotificationHelper(context).showGapNotice(seconds, unchecked) }

    /** True when shown. Bounded (the caller waits at most [POST_BOUND_MS]); never throws. */
    fun post(context: Context, seconds: Int, unchecked: Boolean): Boolean {
        val answer = runCatching { BoundedCall.run(BoundedName.TAKEOVER_NOTICE, POST_BOUND_MS) { poster(context, seconds, unchecked) } }.getOrNull()
        return (answer as? BoundedResult.Done)?.value == true
    }

    private const val POST_BOUND_MS = 500L
}
