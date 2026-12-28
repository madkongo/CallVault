/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import androidx.annotation.StringRes
import com.baba.callvault.R

/** Which one-sided wording applies: the plain one, or one of the two vivo variants. */
enum class OneSidedKind { PLAIN, VIVO, VIVO_OVERSEAS }

/**
 * Picks the Home status-card line for a failed call (N16/N16b). A call whose start time is known is
 * named by it ("your call (14:11)"), because "your last call" may well be a later one that recorded fine.
 */
object FailedCallWording {
    @StringRes
    fun stringRes(reason: FailureReason, callTimeKnown: Boolean, oneSided: OneSidedKind = OneSidedKind.PLAIN): Int =
        when (reason) {
            FailureReason.EMPTY_FILE -> pick(callTimeKnown, R.string.home_health_failed_empty_at, R.string.home_health_failed_empty)
            FailureReason.NO_AUDIO -> pick(callTimeKnown, R.string.home_health_failed_no_audio_at, R.string.home_health_failed_no_audio)
            FailureReason.NO_SOUND -> pick(callTimeKnown, R.string.home_health_failed_no_sound_at, R.string.home_health_failed_no_sound)
            FailureReason.NO_SOUND_BLUETOOTH -> pick(callTimeKnown, R.string.home_health_failed_no_sound_bluetooth_at, R.string.home_health_failed_no_sound_bluetooth)
            FailureReason.NO_SOUND_MIC_OFF -> pick(callTimeKnown, R.string.home_health_failed_no_sound_mic_off_at, R.string.home_health_failed_no_sound_mic_off)
            FailureReason.NO_SOUND_OTHER_APP -> pick(callTimeKnown, R.string.home_health_failed_no_sound_other_app_at, R.string.home_health_failed_no_sound_other_app)
            FailureReason.PART_SILENT -> pick(callTimeKnown, R.string.home_health_failed_part_silent_at, R.string.home_health_failed_part_silent)
            FailureReason.PART_SILENT_MIC_OFF -> pick(callTimeKnown, R.string.home_health_failed_part_silent_mic_off_at, R.string.home_health_failed_part_silent_mic_off)
            FailureReason.ONE_SIDE_LOST -> pick(callTimeKnown, R.string.home_health_failed_one_side_lost_at, R.string.home_health_failed_one_side_lost)
            FailureReason.OTHER_SIDE_LOST -> pick(callTimeKnown, R.string.home_health_failed_other_side_lost_at, R.string.home_health_failed_other_side_lost)
            FailureReason.OWN_SIDE_MIC_OFF -> pick(callTimeKnown, R.string.home_health_failed_own_side_mic_off_at, R.string.home_health_failed_own_side_mic_off)
            FailureReason.SIDE_LOST -> pick(callTimeKnown, R.string.home_health_failed_side_lost_at, R.string.home_health_failed_side_lost)
            FailureReason.HANDOFF_ENDED -> pick(callTimeKnown, R.string.home_health_handoff_at, R.string.home_health_handoff)
            FailureReason.HANDOFF_UNFINISHED -> R.string.home_call_not_recorded
            FailureReason.DAEMON_DIED -> pick(callTimeKnown, R.string.home_health_failed_daemon_at, R.string.home_health_failed_daemon)
            FailureReason.ONE_SIDED -> when (oneSided) {
                OneSidedKind.PLAIN -> pick(callTimeKnown, R.string.home_health_failed_one_sided_at, R.string.home_health_failed_one_sided)
                OneSidedKind.VIVO -> pick(callTimeKnown, R.string.home_health_failed_one_sided_vivo_at, R.string.home_health_failed_one_sided_vivo)
                OneSidedKind.VIVO_OVERSEAS -> pick(
                    callTimeKnown, R.string.home_health_failed_one_sided_vivo_overseas_at, R.string.home_health_failed_one_sided_vivo_overseas,
                )
            }
            // CUT_OFF_CRASH has its own line with the saved length (Home draws it before asking here); the plain
            // cut-off line is only the safe fallback.
            FailureReason.CUT_OFF, FailureReason.CUT_OFF_CRASH -> pick(callTimeKnown, R.string.home_health_failed_cut_off_at, R.string.home_health_failed_cut_off)
        }

    @StringRes
    private fun pick(known: Boolean, @StringRes at: Int, @StringRes plain: Int): Int = if (known) at else plain
}
