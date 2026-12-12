/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.data.RecordingState
import com.baba.callvault.data.SyncScheduleMode
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioSource
import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.ui.navigation.HomeSection
import com.baba.callvault.utils.safelog.LogKeyed

/**
 * The settings the journal and the report may name (G12-A2, design W3-G12 §3.1): every exported setting, plus the master switch, the
 * mode, the off-Wi-Fi switch and the two folder keys. A closed list of OUR keys: a stored key that is not here is runtime state
 * (pairing refusals, the update tag, the mic-heal state) and is never logged. [LoggedSettingsTest] holds this equal to
 * [AppPreferences.EXPORTABLE_KEYS] plus the extras, so a new setting cannot be forgotten.
 *
 * How a value is told is fixed by its [kind]: a switch, a word from a closed list, a small number, a count, or no value at all
 * ("(text changed)", "(set)"): typed text and folder names never reach a line.
 */
enum class LoggedSetting(val key: String, val kind: Kind, val words: ((String) -> Enum<*>?)? = null) : LogKeyed {
    CARRIER_RECORDING("carrier_recording_enabled", Kind.SWITCH),
    AUTO_RECORD_INCOMING("auto_record_incoming", Kind.SWITCH),
    AUTO_RECORD_OUTGOING("auto_record_outgoing", Kind.SWITCH),
    RECORD_FROM_ANSWER("record_from_answer", Kind.SWITCH),
    AFTER_CALL_MODE("after_call_mode", Kind.WORD, word(AppPreferences.AfterCallMode.entries) { it.key }),
    AFTER_CALL_ASK_STYLE("after_call_ask_style", Kind.WORD, word(AppPreferences.AfterCallAskStyle.entries) { it.key }),
    AFTER_CALL_UNANSWERED("after_call_unanswered", Kind.WORD, word(AppPreferences.AfterCallUnanswered.entries) { it.key }),
    AFTER_CALL_UNANSWERED_HOURS("after_call_unanswered_hours", Kind.COUNT),
    AFTER_CALL_BACKUP_WHILE_WAITING("after_call_backup_while_waiting", Kind.SWITCH),
    AFTER_CALL_ASK_ON_OPEN("after_call_ask_on_open", Kind.SWITCH),
    IGNORE_ANONYMOUS_INCOMING("ignore_anonymous_incoming", Kind.SWITCH),
    IGNORE_CROSS_COUNTRY_INCOMING("ignore_cross_country_incoming", Kind.SWITCH),
    IGNORE_CROSS_COUNTRY_OUTGOING("ignore_cross_country_outgoing", Kind.SWITCH),
    IGNORE_CONTACTS_MODE_INCOMING("ignore_contacts_mode_incoming", Kind.WORD, word(AppPreferences.IgnoreContactsMode.entries) { it.key }),
    IGNORE_CONTACTS_MODE_OUTGOING("ignore_contacts_mode_outgoing", Kind.WORD, word(AppPreferences.IgnoreContactsMode.entries) { it.key }),
    IGNORED_CONTACTS_INCOMING("ignored_contacts_incoming", Kind.ITEMS),
    IGNORED_CONTACTS_OUTGOING("ignored_contacts_outgoing", Kind.ITEMS),
    VOIP_APPLY_IGNORED_CONTACTS("voip_apply_ignored_contacts", Kind.SWITCH),
    RECORD_ONLY_CONTACTS_INCOMING("record_only_contacts_incoming", Kind.ITEMS),
    RECORD_ONLY_CONTACTS_OUTGOING("record_only_contacts_outgoing", Kind.ITEMS),
    AUDIO_SOURCE("audio_source", Kind.WORD, word(ScrcpyAudioSource.entries) { it.cliKey }),
    AUDIO_CODEC("audio_codec", Kind.WORD, word(ScrcpyAudioCodec.entries) { it.cliKey }),
    AUDIO_BITRATE("audio_bitrate", Kind.COUNT),
    RECORD_STEREO("record_stereo", Kind.SWITCH),
    FILE_NAME_TEMPLATE("file_name_template", Kind.TEXT),
    SHOW_SIM_LABEL("show_sim_label", Kind.SWITCH),
    THEME_MODE("theme_mode", Kind.WORD, word(AppPreferences.ThemeMode.entries) { it.key }),
    DYNAMIC_COLOR("dynamic_color", Kind.SWITCH),
    SHOW_TOASTS("show_toasts", Kind.SWITCH),
    VIBRATION("vibration_enabled", Kind.SWITCH),
    START_PAGE("start_page", Kind.WORD, word(HomeSection.entries) { it.key }),
    RETENTION_LINKED("retention_linked", Kind.SWITCH),
    RETENTION_LOCAL_DAYS("retention_local_days", Kind.COUNT),
    RETENTION_DRIVE_DAYS("retention_drive_days", Kind.COUNT),
    RETENTION_TIME_HOUR("retention_time_hour", Kind.COUNT),
    RETENTION_TIME_MINUTE("retention_time_minute", Kind.COUNT),
    STORAGE_CAP_BYTES("storage_cap_bytes", Kind.BYTES),
    MIN_DURATION_SECONDS("min_duration_seconds", Kind.SECONDS),
    WRITE_METADATA_FILE("write_metadata_file", Kind.SWITCH),
    WRITE_TRANSCRIPT_SIDECAR("write_transcript_sidecar", Kind.SWITCH),
    HIDE_RECORDINGS("hide_recordings", Kind.SWITCH),
    KEEP_ORIGINALS_AFTER_MERGE("keep_originals_after_merge", Kind.SWITCH),
    TRASH_KEEP_DAYS("trash_keep_days", Kind.COUNT),
    DELETE_DEFAULT("delete_default", Kind.WORD, word(com.baba.callvault.data.trash.DeleteDefault.entries) { it.key }),
    BACKUP_OTHER_AUDIO("backup_other_audio", Kind.SWITCH),
    DRIVE_WIFI_ONLY("drive_wifi_only", Kind.SWITCH),
    SYNC_SCHEDULE_MODE("sync_schedule_mode", Kind.WORD, word(SyncScheduleMode.entries) { it.key }),
    SYNC_TIME_HOUR("sync_time_hour", Kind.COUNT),
    SYNC_TIME_MINUTE("sync_time_minute", Kind.COUNT),
    SYNC_DAY_OF_WEEK("sync_day_of_week", Kind.COUNT),
    TRANSCRIPTION_MODE("transcription_mode", Kind.WORD, word(TranscriptionMode.entries) { it.key }),
    TRANSCRIPTION_HOUR("transcription_hour", Kind.COUNT),
    TRANSCRIPTION_MINUTE("transcription_minute", Kind.COUNT),
    TRANSCRIPTION_REQUIRES_CHARGING("transcription_requires_charging", Kind.SWITCH),
    TRANSCRIPTION_BATCH_LIMIT("transcription_batch_limit", Kind.COUNT),
    TRANSCRIPTION_CONFIRM_BEFORE_RUN("transcription_confirm_before_run", Kind.SWITCH),
    TRANSCRIPTION_MODEL_ID("transcription_model_id", Kind.WORD, word(TranscriptionModel.entries) { it.id }),
    TRANSCRIPTION_LANGUAGE("transcription_language", Kind.LANGUAGE),
    TRANSCRIPTION_ASK_LANGUAGE("transcription_ask_language", Kind.SWITCH),
    SUMMARY_CONFIRM_REQUIREMENTS("summary_confirm_requirements", Kind.SWITCH),
    SUMMARY_LANGUAGE("summary_language", Kind.LANGUAGE),
    VOIP_RECORDING("voip_recording_enabled", Kind.SWITCH),
    VOIP_AUTO_START("voip_auto_start", Kind.SWITCH),
    VOIP_EXCLUDED_PACKAGES("voip_excluded_packages", Kind.ITEMS),
    WIFI_BOTH_SIDES("wifi_both_sides", Kind.SWITCH),
    VOIP_USER_CALL_APPS("voip_user_call_apps", Kind.ITEMS),
    UPDATE_CHECK("update_check_enabled", Kind.SWITCH),

    // Not exported, but a change of them decides what is recorded or where.
    RECORDING_STATE("recording_state", Kind.WORD, word(RecordingState.entries) { it.key }),
    PRIVILEGED_MODE("privileged_mode", Kind.WORD, word(PrivilegedMode.entries) { it.key }),
    OFFLINE_RECORDING("offline_recording_enabled", Kind.SWITCH),
    RECORDING_FOLDER("recording_folder_uri", Kind.LOCATION),
    DRIVE_FOLDER("drive_folder_uri", Kind.LOCATION),
    ;

    /** How a value is told. */
    enum class Kind { SWITCH, WORD, COUNT, SECONDS, BYTES, ITEMS, TEXT, LANGUAGE, LOCATION }

    override val logKey: String get() = key

    companion object {
        private val BY_KEY: Map<String, LoggedSetting> = entries.associateBy { it.key }

        /** The setting stored under [key], or null for a key that is runtime state (never logged). */
        fun of(key: String?): LoggedSetting? = key?.let { BY_KEY[it] }

        /** The four settings that decide whether a phone call is expected recorded (the gap sweep's history). */
        val EXPECTATION_KEYS: Set<String> = setOf("carrier_recording_enabled", "auto_record_incoming", "auto_record_outgoing", "recording_state")
    }
}

/** The enum constant whose key is the stored text. A top-level function, not the companion's: an enum's entries are built before its companion exists. */
private fun <E : Enum<E>> word(entries: List<E>, keyOf: (E) -> String): (String) -> Enum<*>? = { stored -> entries.firstOrNull { keyOf(it) == stored } }
