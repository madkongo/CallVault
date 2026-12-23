/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DecisionLines

/**
 * The always-on line for call audio that [VoipStrayStartPolicy] held to be a phone call (BabApps #701): the refusal returns before the detector counts a call,
 * so an app call refused that way left nothing in a report. Once per carrier episode. In normal mode every mode event ends the episode, so there it is also
 * at most one line in [NORMAL_GAP_MS]. Main thread, as the detector.
 */
internal class StrayStartNote {
    private var lastNormalAt: Long? = null

    /** [inEpisode]: the episode was already open before this start was judged. Null: nothing new to say. */
    fun refused(inEpisode: Boolean, verdict: VoipStrayStartPolicy.Verdict, managed: Boolean, viaNormalMode: Boolean, nowMs: Long): SafeLine? {
        if (inEpisode) return null
        if (viaNormalMode) {
            if (lastNormalAt?.let { nowMs - it < NORMAL_GAP_MS } == true) return null
            lastNormalAt = nowMs
        }
        return SafeLine.of(DecisionLines.APP_CALL_HELD_AS_PHONE, Arg.code(verdict), Arg.flag(managed), Arg.flag(viaNormalMode))
    }

    companion object { const val NORMAL_GAP_MS = 60_000L }
}
