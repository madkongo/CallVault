/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import com.baba.callvault.data.health.CallOutcome

/**
 * The ONE statement a finished call makes about the gaps a takeover left in its file (G02-D2, BabApps #400, r3 H3). It is made at the end of the call,
 * from the same level record the verdict read, so it covers every gap of the call: the first one, a gap later in the stream, and a call that ended
 * before the both-sides check passed (then "the rest could not be checked"). Pure.
 *
 * It is made for any `Unverified` verdict of a call whose level record holds gap windows (r4: a gapped file that was also unfinished or unmeasured must
 * still say so). Every failure rule outranks these verdicts, so a call that also failed says the failure, not this; `Verified` cannot hold a gap.
 */
object GapStatement {
    /** What to say: the total length of every gap in whole seconds (rounded up, at least 1) and whether the audio after the first gap was never checked. */
    data class Say(val seconds: Int, val unchecked: Boolean)

    fun of(outcome: CallOutcome, track: CaptureLevelTrack?, unchecked: Boolean): Say? {
        if (outcome !is CallOutcome.Unverified || track == null) return null
        val gapWindows = track.gapWindows(0, track.windows)
        if (gapWindows <= 0) return null
        val gapMs = gapWindows.toLong() * CaptureLevelTrack.WINDOW_MS
        return Say(secondsOf(gapMs), unchecked)
    }

    /** The seconds shown: [gapMs] rounded UP to a whole second, at least 1 (a gap is never shown as "0 s"). */
    fun secondsOf(gapMs: Long): Int = ((gapMs.coerceAtLeast(0L) + 999L) / 1000L).coerceIn(1L, 99_999L).toInt()
}
