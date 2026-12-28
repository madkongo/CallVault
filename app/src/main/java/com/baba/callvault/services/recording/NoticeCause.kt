/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import androidx.annotation.StringRes
import com.baba.callvault.R

/** Which kind of call a notice is about. [NONE] is a notice about no call (a repair, a Drive copy): it is never folded. */
enum class NoticeRoute { PHONE, APP, NONE }

/** How bad a notice is, lowest first: a higher one raises a loud alert even inside a run of the same problem (W3-G12 §4.1). */
enum class NoticeSeverity { MINOR, UNVERIFIED, PART_LOST, NOT_RECORDED }

/**
 * Every text the error channel says about a call or a background job, with its severity (W3-G12 §4.1, #374). The notice helper takes a string
 * resource and finds its cause here, so a notice can never be posted without one; NoticeCauseTableTest holds every caller to this table.
 * The enum name is the cause key kept in the run state and written to the always-on line (a closed constant, never text).
 *
 * [quietRepeat] is today's `mayRepeatQuietly` list: a notice about something that did not cost the recording, which clears on a tap and
 * after a day. [NOT_IN_TABLE] is only for a text this table does not know; it counts as the worst case, so it alerts.
 */
enum class NoticeCause(@param:StringRes val res: Int, val severity: NoticeSeverity, val quietRepeat: Boolean = false) {
    // NOT_RECORDED: the call has no recording, or it is empty.
    UNEXPECTED_ERROR(R.string.recording_unexpected_error, NoticeSeverity.NOT_RECORDED),
    START_FAILED(R.string.recording_error_start_failed, NoticeSeverity.NOT_RECORDED),
    // BabApps #554 (b): the start-failed text split by the readiness cause (S-8, S-9); (c) the folded "may have been missed" (S-15).
    START_FAILED_NO_WIFI(R.string.recording_error_start_failed_no_wifi, NoticeSeverity.NOT_RECORDED),
    START_FAILED_ALLOW_WIFI(R.string.recording_error_start_failed_allow_wifi, NoticeSeverity.NOT_RECORDED),
    POSSIBLE_MISS(R.string.outage_calls_may_have_been_missed, NoticeSeverity.NOT_RECORDED),
    FILE_CREATION_FAILED(R.string.recording_error_file_creation, NoticeSeverity.NOT_RECORDED),
    FOLDER_MISSING(R.string.recording_error_folder_missing, NoticeSeverity.NOT_RECORDED),
    DAEMON_DIED(R.string.recording_error_daemon_died, NoticeSeverity.NOT_RECORDED),
    CAPTURE_NEVER_STARTED(R.string.recording_error_capture_never_started, NoticeSeverity.NOT_RECORDED),
    STORAGE_FULL_EMPTY(R.string.storage_full_empty_text, NoticeSeverity.NOT_RECORDED),
    EMPTY_FILE(R.string.recording_error_empty_file, NoticeSeverity.NOT_RECORDED),
    EMPTY_FILE_SHIZUKU(R.string.recording_error_empty_file_shizuku, NoticeSeverity.NOT_RECORDED),
    NO_SOUND(R.string.carrier_call_silent, NoticeSeverity.NOT_RECORDED),
    NO_SOUND_BLUETOOTH(R.string.carrier_call_silent_bluetooth, NoticeSeverity.NOT_RECORDED),
    NO_SOUND_MIC_OFF(R.string.carrier_call_silent_mic_off, NoticeSeverity.NOT_RECORDED),
    NO_SOUND_OTHER_APP(R.string.carrier_call_silent_other_app, NoticeSeverity.NOT_RECORDED),
    APP_CALL_MIC_NO_AUDIO(R.string.voip_mic_no_audio, NoticeSeverity.NOT_RECORDED),
    APP_CALL_NOT_READY(R.string.voip_missed_not_ready, NoticeSeverity.NOT_RECORDED),
    APP_CALL_NO_FOLDER(R.string.voip_missed_no_folder, NoticeSeverity.NOT_RECORDED),
    APP_CALL_TOO_LATE(R.string.voip_missed_too_late, NoticeSeverity.NOT_RECORDED),
    APP_CALL_CAPTURE_FAILED(R.string.voip_missed_capture_failed, NoticeSeverity.NOT_RECORDED),
    APP_CALL_HANDOFF_NOT_TAKEN(R.string.voip_missed_handoff_not_taken, NoticeSeverity.NOT_RECORDED),

    // PART_LOST: some of the call is recorded, some is not.
    HANDOFF_ENDED(R.string.recording_error_handoff_ended, NoticeSeverity.PART_LOST),
    STORAGE_FULL_CUT_SHORT(R.string.storage_full_cut_short_text, NoticeSeverity.PART_LOST),
    LATE_FINISH_FAILED(R.string.recording_error_late_finish_failed, NoticeSeverity.PART_LOST),
    WIFI_SWITCH_ABORTED(R.string.wifi_call_switch_aborted, NoticeSeverity.PART_LOST),
    WIFI_ONE_SIDED(R.string.wifi_call_one_sided, NoticeSeverity.PART_LOST),
    PART_SILENT(R.string.carrier_call_part_silent, NoticeSeverity.PART_LOST),
    PART_SILENT_MIC_OFF(R.string.carrier_call_part_silent_mic_off, NoticeSeverity.PART_LOST),
    SIDE_LOST(R.string.carrier_call_side_lost, NoticeSeverity.PART_LOST),
    ONE_SIDE_LOST(R.string.carrier_call_one_side_lost, NoticeSeverity.PART_LOST),
    OTHER_SIDE_LOST(R.string.carrier_call_other_side_lost, NoticeSeverity.PART_LOST),
    OWN_SIDE_MIC_OFF(R.string.carrier_call_own_side_mic_off, NoticeSeverity.PART_LOST),
    APP_CALL_MIC_SHORT_SAVED(R.string.voip_mic_short_saved, NoticeSeverity.PART_LOST),
    APP_CALL_MIC_YIELDED(R.string.voip_mic_yielded_warning, NoticeSeverity.PART_LOST),
    APP_CALL_MIC_SHARING_IGNORED(R.string.voip_mic_sharing_ignored_warning, NoticeSeverity.PART_LOST),
    APP_CALL_RECORDER_DIED(R.string.voip_recorder_died_warning, NoticeSeverity.PART_LOST),
    APP_CALL_ONE_SIDED(R.string.voip_one_sided_warning, NoticeSeverity.PART_LOST),
    APP_CALL_ONE_SIDED_VIVO(R.string.voip_one_sided_warning_vivo, NoticeSeverity.PART_LOST),
    APP_CALL_ONE_SIDED_VIVO_OVERSEAS(R.string.voip_one_sided_warning_vivo_overseas, NoticeSeverity.PART_LOST),

    // UNVERIFIED: recorded, but the far side could not be checked.
    WIFI_FAR_UNKNOWN(R.string.wifi_call_far_unknown, NoticeSeverity.UNVERIFIED, quietRepeat = true),
    WIFI_SWITCH_FAILED(R.string.wifi_call_switch_failed, NoticeSeverity.UNVERIFIED, quietRepeat = true),

    // MINOR / no call: today's per-text slot and quiet-repeat rule (route NONE).
    DRIVE_COPY_FAILED(R.string.recording_error_drive_copy_failed, NoticeSeverity.MINOR, quietRepeat = true),
    REPAIRED(R.string.recording_repaired, NoticeSeverity.MINOR),
    REPAIR_FAILED(R.string.recording_error_repair_failed, NoticeSeverity.MINOR),
    REPAIRED_UNVERIFIED(R.string.recording_repaired_unverified, NoticeSeverity.MINOR),
    REPAIRED_PARTIAL(R.string.recording_repaired_partial, NoticeSeverity.MINOR),

    /** A text the table does not know. Never produced by a listed caller (NoticeCauseTableTest). */
    NOT_IN_TABLE(0, NoticeSeverity.NOT_RECORDED),
    ;

    companion object {
        private val byRes: Map<Int, NoticeCause> = entries.filter { it.res != 0 }.associateBy { it.res }

        /** The cause of the string resource [res], or null when it is not in the table. */
        fun of(@StringRes res: Int): NoticeCause? = byRes[res]
    }
}
