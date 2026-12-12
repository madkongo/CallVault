/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import androidx.annotation.StringRes
import com.baba.callvault.R
import com.baba.callvault.data.settings.DeletingSettings

/** The Settings row's own label for a stored key, so the Home card names what the user sees; a key with no row here falls back to its id. */
internal object SettingLabels {

    @StringRes
    fun of(key: String): Int? = when (key) {
        DeletingSettings.RETENTION_LOCAL -> R.string.g09_import_name_keep_local
        DeletingSettings.RETENTION_DRIVE -> R.string.g09_import_name_keep_drive
        DeletingSettings.STORAGE_CAP -> R.string.g09_import_name_space_limit
        DeletingSettings.MIN_DURATION -> R.string.g09_import_name_min_length
        DeletingSettings.TRASH_KEEP_DAYS -> R.string.trash_keep_label
        DeletingSettings.DELETE_DEFAULT -> R.string.trash_delete_default_label
        "auto_record_incoming" -> R.string.settings_auto_record_incoming
        "auto_record_outgoing" -> R.string.settings_auto_record_outgoing
        "audio_source" -> R.string.settings_audio_source
        "audio_codec" -> R.string.settings_audio_codec
        "audio_bitrate" -> R.string.settings_audio_bitrate
        "carrier_recording_enabled" -> R.string.settings_carrier_recording
        "record_from_answer" -> R.string.settings_record_from_answer
        "ignore_anonymous_incoming" -> R.string.settings_ignore_anonymous_incoming
        "ignore_cross_country_incoming" -> R.string.settings_ignore_cross_country_incoming
        "ignore_cross_country_outgoing" -> R.string.settings_ignore_cross_country_outgoing
        "ignore_contacts_mode_incoming" -> R.string.settings_ignore_contacts_incoming
        "ignore_contacts_mode_outgoing" -> R.string.settings_ignore_contacts_outgoing
        "ignored_contacts_incoming" -> R.string.settings_select_contacts_incoming
        "ignored_contacts_outgoing" -> R.string.settings_select_contacts_outgoing
        "record_only_contacts_incoming" -> R.string.settings_select_record_only_incoming
        "record_only_contacts_outgoing" -> R.string.settings_select_record_only_outgoing
        "voip_recording_enabled" -> R.string.settings_voip_recording_label
        "voip_auto_start" -> R.string.settings_voip_auto_start_label
        "voip_apply_ignored_contacts" -> R.string.settings_voip_ignore_contacts_label
        "voip_excluded_packages" -> R.string.settings_voip_apps_label
        "voip_user_call_apps" -> R.string.g03c_voip_user_call_apps_label
        "wifi_both_sides" -> R.string.settings_wifi_both_sides_label
        "record_stereo" -> R.string.settings_audio_channels
        "show_sim_label" -> R.string.settings_sim_label_label
        "dynamic_color" -> R.string.settings_dynamic_color
        "show_toasts" -> R.string.settings_show_toasts
        "vibration_enabled" -> R.string.settings_vibration_enabled
        "retention_linked" -> R.string.retention_linked_label
        "retention_time_hour", "retention_time_minute" -> R.string.retention_time_label
        "write_metadata_file" -> R.string.settings_metadata_file_label
        "write_transcript_sidecar" -> R.string.settings_transcript_sidecar_label
        "hide_recordings" -> R.string.settings_hide_recordings_label
        "keep_originals_after_merge" -> R.string.settings_merge_keep_originals_title
        "backup_other_audio" -> R.string.settings_other_audio_label
        "drive_wifi_only" -> R.string.settings_drive_wifi_only_label
        "sync_schedule_mode", "sync_time_hour", "sync_time_minute" -> R.string.wizard_schedule_mode_label
        "sync_day_of_week" -> R.string.wizard_schedule_day_label
        "transcription_mode" -> R.string.transcription_mode_label
        "transcription_hour", "transcription_minute" -> R.string.transcription_time_label
        "transcription_model_id" -> R.string.transcription_model_label
        "transcription_batch_limit" -> R.string.transcription_batch_label
        "transcription_requires_charging" -> R.string.transcription_charging_title
        "transcription_confirm_before_run" -> R.string.transcription_confirm_title
        "transcription_ask_language" -> R.string.transcription_ask_language_title
        "transcription_language" -> R.string.transcription_language_label
        "summary_language" -> R.string.summary_language_label
        "summary_confirm_requirements" -> R.string.summary_requirements_toggle_label
        "after_call_mode" -> R.string.settings_after_call_mode_label
        "after_call_ask_style" -> R.string.settings_after_call_style_label
        "after_call_unanswered" -> R.string.settings_after_call_unanswered_label
        "after_call_unanswered_hours" -> R.string.settings_after_call_delay_label
        "after_call_backup_while_waiting" -> R.string.settings_after_call_backup_label
        "after_call_ask_on_open" -> R.string.settings_after_call_on_open_label
        "theme_mode" -> R.string.settings_theme_mode
        "start_page" -> R.string.settings_start_page
        "file_name_template" -> R.string.settings_file_name_template
        "update_check_enabled" -> R.string.settings_update_check_label
        else -> null
    }
}
