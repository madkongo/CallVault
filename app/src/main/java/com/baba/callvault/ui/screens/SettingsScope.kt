/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import com.baba.callvault.data.StorageTarget
import com.baba.callvault.ui.navigation.HomeSection

/**
 * Which page Settings was opened from, and therefore which groups the new Settings screen shows.
 *
 * See `docs/dev-notes/2026-10-20-settings-per-page-plan.md`.
 */
enum class SettingsScope { RECORDINGS, TRANSCRIPTS, SUMMARIES, ALL }

/**
 * One card on the new Settings screen, grouped by what the user wants to do (round 2, agreed 2026-10-21).
 * The rows came from the removed classic screen and still read and write the same preferences, so a revert
 * of that removal (docs/dev-notes/rollback/classic-settings-removal.md) loses nothing.
 *
 * [key] is what the screen remembers as "the open group". It does not reuse the removed classic screen's
 * section keys, so a revert finds that screen's state undisturbed.
 */
enum class SettingsGroup(val key: String) {
    /** "Recording": phone calls, app calls, then what applies to all calls (round 4). */
    CALLS_TO_RECORD("group_calls_to_record"),

    /** Contact lists, anonymous and other-country calls, the app-call skip switch, short calls. */
    CALLS_TO_SKIP("group_calls_to_skip"),

    /** Audio source, codec and bit rate, and the file-name template. */
    SOUND_AND_NAMES("group_sound_and_names"),

    /** Device / Drive, the folders, the upload schedule, and what lands beside each recording. */
    SAVE_AND_SYNC("group_save_and_sync"),

    /** Retention, the space limit and when it runs, and keeping originals after a merge. */
    CLEANING_UP("group_cleaning_up"),

    /** The removed classic Experimental ▸ Resilience rows, in the order of [ConnectionRows]. */
    CONNECTION("group_connection"),

    /**
     * Transcription and summaries in one card (BabApps item 135), with three sub-headers: the speech model and
     * language (where to transcribe (#48), the model and its download, the language, ask each time), when to
     * transcribe (mode, run time, calls per run, only while charging, ask before transcribing), and the
     * summaries (the summary model and the editable summary language). It replaces the three cards
     * `group_model_and_language`, `group_when_to_transcribe` and `group_summaries`; no preference key changed.
     */
    TRANSCRIPTION_AND_SUMMARIES("group_transcription_and_summaries"),

    /** The app itself: language, look, toasts, app lock, screenshots, updates, settings backup. */
    APP("group_app"),

    /** Debug, then About. */
    HELP_AND_ABOUT("group_help_and_about");

    companion object {
        fun fromKey(key: String?): SettingsGroup? = entries.firstOrNull { it.key == key }
    }
}

/**
 * Opens the Settings panel with one group already open and scrolled to, or null where there is no panel
 * (previews, tests). Provided by the router; a composition local so the dialogs and cards that need it do
 * not each have to be handed a callback through every screen between them and the router.
 */
val LocalOpenSettingsGroup = androidx.compose.runtime.staticCompositionLocalOf<((SettingsGroup) -> Unit)?> { null }

/** The one table that says which groups each scope shows, in what order, and what each group holds. */
object SettingsGroups {

    private val RECORDINGS = listOf(
        SettingsGroup.CALLS_TO_RECORD,
        SettingsGroup.CALLS_TO_SKIP,
        SettingsGroup.SOUND_AND_NAMES,
        SettingsGroup.SAVE_AND_SYNC,
        SettingsGroup.CLEANING_UP,
        SettingsGroup.CONNECTION,
    )

    private val TRANSCRIPTS = listOf(SettingsGroup.TRANSCRIPTION_AND_SUMMARIES)

    /** The Summaries page shows the same one card as Transcripts: they are one section now (item 135). */
    private val SUMMARIES = TRANSCRIPTS

    /** Every setting, nothing lost: each page's groups, then the app-wide ones. */
    private val ALL = RECORDINGS + TRANSCRIPTS + listOf(
        SettingsGroup.APP,
        SettingsGroup.HELP_AND_ABOUT,
    )

    fun forScope(scope: SettingsScope): List<SettingsGroup> = when (scope) {
        SettingsScope.RECORDINGS -> RECORDINGS
        SettingsScope.TRANSCRIPTS -> TRANSCRIPTS
        SettingsScope.SUMMARIES -> SUMMARIES
        SettingsScope.ALL -> ALL
    }

    /**
     * The page whose Settings holds [group], for a shortcut that opens Settings straight at one group (the
     * "No speech model yet" dialog, the summary card). Never [SettingsScope.ALL]: that one is the hub's.
     */
    fun pageOf(group: SettingsGroup): SettingsScope = when (group) {
        in RECORDINGS -> SettingsScope.RECORDINGS
        in TRANSCRIPTS -> SettingsScope.TRANSCRIPTS
        else -> SettingsScope.ALL
    }

    /** The scope Settings opens in from each page's settings icon. The main screen shows everything. */
    fun scopeFor(section: HomeSection): SettingsScope = when (section) {
        HomeSection.Hub -> SettingsScope.ALL
        HomeSection.Recordings -> SettingsScope.RECORDINGS
        HomeSection.Transcripts -> SettingsScope.TRANSCRIPTS
        HomeSection.Summaries -> SettingsScope.SUMMARIES
        // A collection mixes calls, transcripts and summaries: the whole of Settings (#690 D12).
        HomeSection.Collections -> SettingsScope.ALL
    }

    /**
     * The row composables each group's body calls, by name. `ScopedSettingsScreenTest` checks every Settings row
     * is in some group of ALL, and `ScopedSettingsScreenTest` checks each body really calls these.
     */
    fun rowsOf(group: SettingsGroup): List<String> = when (group) {
        SettingsGroup.CALLS_TO_RECORD -> listOf(
            "CarrierRecordingRow", "VoipRecordingSwitch", "VoipAppPicker",
            "AutoRecordIncomingRow", "AutoRecordOutgoingRow", "RecordSimRow", "WifiBothSidesRow", "CallWatchRow", "RecordFromAnswerRow", "VoipAutoStartRow",
            "CallPopupsRow", "VibrationRow", "AfterCallModeRow", "AfterCallAskStyleRow", "AfterCallBackupRow", "AfterCallUnansweredRow", "AfterCallDelayRow", "AfterCallOnOpenRow",
        )
        SettingsGroup.CALLS_TO_SKIP -> listOf(
            "IgnoreContactsIncomingRow", "IgnoreContactsOutgoingRow", "IgnoreAnonymousIncomingRow",
            "IgnoreCrossCountryIncomingRow", "IgnoreCrossCountryOutgoingRow", "VoipIgnoreContactsRow",
            "MinDurationRow",
        )
        SettingsGroup.SOUND_AND_NAMES -> listOf("AudioSection", "FileNameTemplateRow", "SimLabelRow")
        SettingsGroup.SAVE_AND_SYNC -> listOf(
            "StorageTargetRow", "RecordingFolderRow", "DriveFolderRow", "UploadScheduleSubSection", "WifiOnlyRow", "OtherAudioRow", "UploadAgainRow",
            "HideRecordingsRow", "MetadataFileRow", "TranscriptSidecarRow",
        )
        SettingsGroup.CLEANING_UP -> listOf("TrashSettingsRows", "RetentionPolicyRows")
        SettingsGroup.CONNECTION -> listOf("ConnectionRows")
        SettingsGroup.TRANSCRIPTION_AND_SUMMARIES -> listOf(
            "TranscriptionServiceRows", "TranscriptionModelChoiceRow", "TranscriptionModelDownloadRows",
            "TranscriptionLanguageRows",
            "TranscriptionScheduleRows", "TranscriptionConfirmRow", "TranscriptionModeNote",
            "SummaryLanguageRow", "SummarySettingsRows",
        )
        SettingsGroup.APP -> listOf("AppearanceRows", "PrivacySubSection", "UpdatesSubSection", "ExportImportRow")
        SettingsGroup.HELP_AND_ABOUT -> listOf("BugReportSection", "AboutSection")
    }

    /**
     * The preference keys (and gated-switch ids) each group's rows read and write. `SettingsGroupsTest` checks
     * every exportable setting and every gated switch has a home in ALL.
     */
    fun settingKeysOf(group: SettingsGroup): List<String> = when (group) {
        SettingsGroup.CALLS_TO_RECORD -> listOf(
            "carrier_recording_enabled", "voip_recording_enabled", "voip_recording", "voip_excluded_packages", "voip_user_call_apps", "wifi_both_sides",
            "auto_record_incoming", "auto_record_outgoing", "record_auto_sim", "record_from_answer", "voip_auto_start",
            "show_toasts", "vibration_enabled", "after_call_mode", "after_call_ask_style", "after_call_backup_while_waiting", "after_call_unanswered",
            "after_call_unanswered_hours", "after_call_ask_on_open",
        )
        SettingsGroup.CALLS_TO_SKIP -> listOf(
            "ignore_contacts_mode_incoming", "ignore_contacts_mode_outgoing",
            "ignored_contacts_incoming", "ignored_contacts_outgoing",
            "record_only_contacts_incoming", "record_only_contacts_outgoing",
            "ignore_anonymous_incoming", "ignore_cross_country_incoming", "ignore_cross_country_outgoing",
            "voip_apply_ignored_contacts", "min_duration_seconds",
        )
        SettingsGroup.SOUND_AND_NAMES -> listOf("audio_source", "audio_codec", "audio_bitrate", "record_stereo", "file_name_template", "show_sim_label")
        SettingsGroup.SAVE_AND_SYNC -> listOf(
            "storage_target", "recording_folder_uri", "drive_folder_uri",
            "sync_schedule_mode", "sync_time_hour", "sync_time_minute", "sync_day_of_week",
            "hide_recordings", "write_metadata_file", "write_transcript_sidecar", "backup_other_audio", "drive_wifi_only",
        )
        SettingsGroup.CLEANING_UP -> listOf(
            "retention_linked", "retention_local_days", "retention_drive_days",
            "retention_time_hour", "retention_time_minute", "storage_cap_bytes",
            "trash_keep_days", "delete_default",
        )
        SettingsGroup.CONNECTION -> listOf(
            "handoff_persist", "offline_recording", "wd_enforced", "wd_auto_approve_network", "wd_never_turn_off", "wd_during_calls",
            "keep_paired_answer", "keep_paired_original_ms",
        )
        SettingsGroup.TRANSCRIPTION_AND_SUMMARIES -> listOf(
            "transcription_service", "transcription_cloud_mobile_data", "transcription_custom_base_url",
            "transcription_custom_model", "transcription_model_id", "transcription_language",
            "transcription_ask_language",
            "transcription_mode", "transcription_hour", "transcription_minute",
            "transcription_requires_charging", "transcription_batch_limit", "transcription_confirm_before_run",
            "transcription_after_call_sim",
            "summary_confirm_requirements", "summary_language",
        )
        SettingsGroup.APP -> listOf("theme_mode", "dynamic_color", "start_page", "update_check_enabled")
        SettingsGroup.HELP_AND_ABOUT -> listOf("logging_enabled")
    }
}

/** The rows of "Save and sync", in screen order. */
enum class SaveAndSyncRow {
    STORAGE_TARGET, RECORDING_FOLDER, DRIVE_FOLDER, UPLOAD_SCHEDULE, WIFI_ONLY, OTHER_AUDIO, UPLOAD_AGAIN, HIDE_RECORDINGS, METADATA_FILE, TRANSCRIPT_SIDECAR,
}

/**
 * Which "Save and sync" rows show for a storage target. The recording folder always does: even Drive-only
 * records into it first and deletes the local copy after the upload. The Drive folder and the upload schedule
 * only mean something when something is uploaded, so "On this device only" hides them — showing the schedule
 * under Drive is what makes the two read as one thing (round 3, 2026-10-21).
 */
object SaveAndSyncRows {
    fun uploads(target: StorageTarget): Boolean = target != StorageTarget.LOCAL

    fun visibleRows(target: StorageTarget): List<SaveAndSyncRow> = SaveAndSyncRow.entries.filter { row ->
        when (row) {
            SaveAndSyncRow.DRIVE_FOLDER, SaveAndSyncRow.UPLOAD_SCHEDULE, SaveAndSyncRow.WIFI_ONLY, SaveAndSyncRow.OTHER_AUDIO, SaveAndSyncRow.UPLOAD_AGAIN -> uploads(target)
            else -> true
        }
    }
}
