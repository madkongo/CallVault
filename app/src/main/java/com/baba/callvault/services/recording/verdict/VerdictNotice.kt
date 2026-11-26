/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.verdict

import androidx.annotation.StringRes
import com.baba.callvault.R
import com.baba.callvault.data.health.CallOutcome
import com.baba.callvault.data.health.FailureReason
import com.baba.callvault.services.recording.NoSoundCause

/**
 * The notice a finished carrier call raises, from its verdict (BabApps #432): the same outcome the Home card is built from, so the
 * two can never disagree. Null when the call says nothing (verified, not connected, unverified) or when another path already
 * said it (a lost recorder, an empty file, a one-sided app call have their own notices).
 */
object VerdictNotice {

    @StringRes
    fun noticeRes(outcome: CallOutcome): Int? {
        val reason = (outcome as? CallOutcome.Failed)?.reason ?: return null
        return when (reason) {
            FailureReason.PART_SILENT -> R.string.carrier_call_part_silent
            FailureReason.PART_SILENT_MIC_OFF -> R.string.carrier_call_part_silent_mic_off
            FailureReason.SIDE_LOST -> R.string.carrier_call_side_lost
            FailureReason.ONE_SIDE_LOST -> R.string.carrier_call_one_side_lost
            FailureReason.OTHER_SIDE_LOST -> R.string.carrier_call_other_side_lost
            FailureReason.OWN_SIDE_MIC_OFF -> R.string.carrier_call_own_side_mic_off
            else -> NoSoundCause.entries.firstOrNull { it.reason == reason }?.noticeRes
        }
    }
}
