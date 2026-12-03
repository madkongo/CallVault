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
 * The notice that tells the user a recording resumed after a gap (G02-D2, BabApps #400, r2 H3): "Recording resumed after a gap of N s. That part
 * of the call is not in the file." Posted once per call, when the both-sides gate passes, because from that moment the file is the user's recording
 * with a hole in it. A takeover turns today's loud early end into a partial success, and a partial success the user is not told about is a file that
 * looks complete and is not. Silent (no sound, no vibration): it is posted in the middle of a call.
 */
object TakeoverNotice {
    /** The seconds shown: the gap rounded UP to a whole second, at least 1 (a gap is never shown as "0 s"). */
    fun seconds(gapMs: Long): Int = ((gapMs.coerceAtLeast(0L) + 999L) / 1000L).coerceIn(1L, 99_999L).toInt()

    /** Posting seam for tests. True when the notice was shown. */
    @androidx.annotation.VisibleForTesting
    internal var poster: (Context, Int) -> Boolean = { context, seconds -> RecordingNotificationHelper(context).showResumedNotice(seconds) }

    /** True when shown. Bounded (the drain thread waits at most [POST_BOUND_MS]); never throws. */
    fun post(context: Context, gapMs: Long): Boolean {
        val seconds = seconds(gapMs)
        val answer = runCatching { BoundedCall.run(BoundedName.TAKEOVER_NOTICE, POST_BOUND_MS) { poster(context, seconds) } }.getOrNull()
        return (answer as? BoundedResult.Done)?.value == true
    }

    private const val POST_BOUND_MS = 500L
}
