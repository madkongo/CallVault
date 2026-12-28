/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording.verdict

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallLines

/**
 * BabApps #685: what a recorder helper death meant for one carrier call's recording. NONE: watched, the helper lived.
 * HANDOFF_CONTINUED: it died, and the app's own capture (resilient recording) went on. DIRECT_CUT: it died, and the capture
 * it owned ended there. A call that was never watched (local capture, or no capture at all) has no value (null).
 */
enum class HelperDeath {
    NONE, HANDOFF_CONTINUED, DIRECT_CUT;

    companion object {
        /** The verdict line's part: ` helper_died=<word>` and, after a death, ` helper_died_at_ms=<ms into the recording>`. */
        fun verdictPart(death: HelperDeath?, diedAtMs: Long): SafeLine = when (death) {
            null -> SafeLine.of(CallLines.VERDICT_HELPER_NOT_WATCHED)
            NONE -> SafeLine.of(CallLines.VERDICT_HELPER_NO)
            HANDOFF_CONTINUED -> SafeLine.of(CallLines.VERDICT_HELPER_HANDOFF, Arg.ms(diedAtMs))
            DIRECT_CUT -> SafeLine.of(CallLines.VERDICT_HELPER_CUT, Arg.ms(diedAtMs))
        }
    }
}
