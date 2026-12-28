/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import com.baba.callvault.R
import org.junit.Assert.assertEquals
import org.junit.Test

class FailedCallWordingTest {

    private val withTime = mapOf(
        FailureReason.EMPTY_FILE to R.string.home_health_failed_empty_at,
        FailureReason.NO_AUDIO to R.string.home_health_failed_no_audio_at,
        FailureReason.NO_SOUND to R.string.home_health_failed_no_sound_at,
        FailureReason.NO_SOUND_BLUETOOTH to R.string.home_health_failed_no_sound_bluetooth_at,
        FailureReason.PART_SILENT to R.string.home_health_failed_part_silent_at,
        FailureReason.PART_SILENT_MIC_OFF to R.string.home_health_failed_part_silent_mic_off_at,
        FailureReason.SIDE_LOST to R.string.home_health_failed_side_lost_at,
        FailureReason.OTHER_SIDE_LOST to R.string.home_health_failed_other_side_lost_at,
        FailureReason.ONE_SIDE_LOST to R.string.home_health_failed_one_side_lost_at,
        FailureReason.OWN_SIDE_MIC_OFF to R.string.home_health_failed_own_side_mic_off_at,
        FailureReason.NO_SOUND_OTHER_APP to R.string.home_health_failed_no_sound_other_app_at,
        FailureReason.NO_SOUND_MIC_OFF to R.string.home_health_failed_no_sound_mic_off_at,
        FailureReason.HANDOFF_ENDED to R.string.home_health_handoff_at,
        FailureReason.HANDOFF_UNFINISHED to R.string.home_call_not_recorded,
        FailureReason.DAEMON_DIED to R.string.home_health_failed_daemon_at,
        FailureReason.ONE_SIDED to R.string.home_health_failed_one_sided_at,
        FailureReason.CUT_OFF to R.string.home_health_failed_cut_off_at,
        FailureReason.CUT_OFF_CRASH to R.string.home_health_failed_cut_off_at,
    )
    private val withoutTime = mapOf(
        FailureReason.EMPTY_FILE to R.string.home_health_failed_empty,
        FailureReason.NO_AUDIO to R.string.home_health_failed_no_audio,
        FailureReason.NO_SOUND to R.string.home_health_failed_no_sound,
        FailureReason.NO_SOUND_BLUETOOTH to R.string.home_health_failed_no_sound_bluetooth,
        FailureReason.PART_SILENT to R.string.home_health_failed_part_silent,
        FailureReason.PART_SILENT_MIC_OFF to R.string.home_health_failed_part_silent_mic_off,
        FailureReason.SIDE_LOST to R.string.home_health_failed_side_lost,
        FailureReason.OTHER_SIDE_LOST to R.string.home_health_failed_other_side_lost,
        FailureReason.ONE_SIDE_LOST to R.string.home_health_failed_one_side_lost,
        FailureReason.OWN_SIDE_MIC_OFF to R.string.home_health_failed_own_side_mic_off,
        FailureReason.NO_SOUND_OTHER_APP to R.string.home_health_failed_no_sound_other_app,
        FailureReason.NO_SOUND_MIC_OFF to R.string.home_health_failed_no_sound_mic_off,
        FailureReason.HANDOFF_ENDED to R.string.home_health_handoff,
        FailureReason.HANDOFF_UNFINISHED to R.string.home_call_not_recorded,
        FailureReason.DAEMON_DIED to R.string.home_health_failed_daemon,
        FailureReason.ONE_SIDED to R.string.home_health_failed_one_sided,
        FailureReason.CUT_OFF to R.string.home_health_failed_cut_off,
        // The crash line is drawn by Home before this table is asked (it carries the saved length); fallback only.
        FailureReason.CUT_OFF_CRASH to R.string.home_health_failed_cut_off,
    )

    @Test
    fun `every reason has an at-time variant and an old one, and the table covers every reason`() {
        assertEquals(FailureReason.entries.toSet(), withTime.keys)
        assertEquals(FailureReason.entries.toSet(), withoutTime.keys)
    }

    @Test
    fun `a known call time picks the at variant for every reason`() {
        for ((reason, res) in withTime) assertEquals("$reason", res, FailedCallWording.stringRes(reason, callTimeKnown = true))
    }

    @Test
    fun `an unknown call time keeps the old wording for every reason`() {
        for ((reason, res) in withoutTime) assertEquals("$reason", res, FailedCallWording.stringRes(reason, callTimeKnown = false))
    }

    @Test
    fun `the vivo one-sided variants follow the same known or unknown rule`() {
        assertEquals(R.string.home_health_failed_one_sided_vivo_at,
            FailedCallWording.stringRes(FailureReason.ONE_SIDED, true, OneSidedKind.VIVO))
        assertEquals(R.string.home_health_failed_one_sided_vivo_overseas_at,
            FailedCallWording.stringRes(FailureReason.ONE_SIDED, true, OneSidedKind.VIVO_OVERSEAS))
        assertEquals(R.string.home_health_failed_one_sided_vivo,
            FailedCallWording.stringRes(FailureReason.ONE_SIDED, false, OneSidedKind.VIVO))
        assertEquals(R.string.home_health_failed_one_sided_vivo_overseas,
            FailedCallWording.stringRes(FailureReason.ONE_SIDED, false, OneSidedKind.VIVO_OVERSEAS))
    }
}
