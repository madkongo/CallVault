/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present kitsumed (Med)
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.data

import com.baba.callvault.utils.safelog.templates.WdLines
import com.baba.callvault.utils.safelog.templates.LibraryLines
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.Arg
import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import androidx.core.net.toUri
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioSource
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.SyncScheduleMode
import com.baba.callvault.data.calls.SimChoice
import com.baba.callvault.transcription.TranscriptionEstimate
import com.baba.callvault.transcription.TranscriptionLanguageChoice
import com.baba.callvault.transcription.cloud.CloudEndpoint
import com.baba.callvault.transcription.cloud.TranscriptionService
import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.ui.navigation.HomeSection
import com.baba.callvault.data.settings.SettingsImportPlan
import com.baba.callvault.data.settings.DistributionFreeze
import com.baba.callvault.data.settings.UnreadableSettings
import com.baba.callvault.utils.AppLogger
import org.json.JSONArray
import org.json.JSONObject

/**
 * AppPreferences wraps [android.content.SharedPreferences] to provide typed access to all
 * user-configurable settings stored on the device.
 */
class AppPreferences(context: Context) {

    companion object {
        private const val PREFS_NAME = "callvault_prefs"

        /** The preferences file, for the settings snapshot's change listener (BabApps #431). */
        const val PREFS_FILE = PREFS_NAME

        /** How many approved access points are remembered; a home mesh has a handful. */
        private const val MAX_APPROVED_ACCESS_POINTS = 64

        /** How many networks an http OK for the custom server is kept for (W3-G13 §17.6). */
        private const val MAX_HTTP_CONSENT_NETWORKS = 32

        /** An http OK given while the host resolved PRIVATE, and one given for any address (security r1 MEDIUM-1). */
        private const val HTTP_OK_PRIVATE = "P|"
        private const val HTTP_OK_ANY = "A|"

        /**
         * How long an approval is trusted before the access point is approved again. CallVault cannot see Android's
         * trusted list, so a network removed from it would otherwise never be approved again.
         */
        const val APPROVED_ACCESS_POINT_TTL_MS = 30L * 24 * 60 * 60 * 1000

        private const val APPROVED_AT_SEPARATOR = '@'

        /**
         * The settings that may be exported and imported — an explicit ALLOW-list, device-independent
         * user preferences only. It is a positive list on purpose: anything not named here (ADB pairing
         * and transport state, SAF folder grants, per-device calibration, the log salt, install/update/
         * wizard state, debug toggles, the dynamically-suffixed transcription calibration keys which are
         * not in [Key] at all) is left out, so a new setting is NOT exported until someone decides it is
         * safe to carry to another device. A unit test checks every id here is a real [Key] id.
         */
        // W3-G13: the recorder trust file `cv_recorder_trust` (install secret, fallback record) is a DIFFERENT prefs file and must never join
        // this set or any transfer: a secret that travelled to another phone would trust nothing there, and it must reset with the install.
        internal val EXPORTABLE_KEYS: Set<String> = setOf(
            // Recording automation
            "carrier_recording_enabled", "auto_record_incoming", "auto_record_outgoing", "record_from_answer",
            "after_call_mode", "after_call_ask_style", "after_call_unanswered", "after_call_unanswered_hours", "after_call_backup_while_waiting", "after_call_ask_on_open",
            // Who to record / ignore
            "ignore_anonymous_incoming", "ignore_cross_country_incoming", "ignore_cross_country_outgoing",
            "ignore_contacts_mode_incoming", "ignore_contacts_mode_outgoing",
            "ignored_contacts_incoming", "ignored_contacts_outgoing", "voip_apply_ignored_contacts",
            "record_only_contacts_incoming", "record_only_contacts_outgoing",
            // Audio + file naming
            "audio_source", "audio_codec", "audio_bitrate", "record_stereo", "file_name_template", "show_sim_label",
            // UI
            "theme_mode", "dynamic_color", "show_toasts", "vibration_enabled", "start_page",
            // Retention / storage policy (not the folder URIs, which are per-device)
            "retention_linked", "retention_local_days", "retention_drive_days",
            "retention_time_hour", "retention_time_minute", "storage_cap_bytes", "min_duration_seconds",
            "write_metadata_file", "write_transcript_sidecar", "hide_recordings", "keep_originals_after_merge",
            // #539 trash bin: how long the trash keeps a delete, and what a delete does (both stricter-import keys, DeletingSettings).
            "trash_keep_days", "delete_default",
            // What goes to Drive (G16 §4.2): the user's choice to back up audio CallVault did not write. Its Drive-only confirmation is
            // pinned to this phone's folders and is never exported.
            "backup_other_audio",
            // G16 §4.1 (#371): back up to Drive only on unmetered Wi-Fi.
            "drive_wifi_only",
            // Sync schedule
            "sync_schedule_mode", "sync_time_hour", "sync_time_minute", "sync_day_of_week",
            // Transcription + summary policy
            "transcription_mode", "transcription_hour", "transcription_minute", "transcription_requires_charging",
            "transcription_batch_limit", "transcription_confirm_before_run", "transcription_model_id",
            "transcription_language", "transcription_ask_language",
            "summary_confirm_requirements", "summary_language",
            // App (VoIP) calls policy
            "voip_recording_enabled", "voip_auto_start", "voip_excluded_packages",
            // G02-D3 (#393): "Record Wi-Fi calls with both sides", on by default.
            "wifi_both_sides",
            // G03-C: the apps the user marked "Treat as a calling app" (a user choice, exported like the exclusion set).
            "voip_user_call_apps",
            // Updates
            "update_check_enabled",
        )

        /** Public key id for the available-update tag, for change-listener comparisons. */
        const val AVAILABLE_UPDATE_TAG_KEY = "available_update_tag"

        /** Public key id for the privileged mode, so the UI can react the moment it changes. */
        const val PRIVILEGED_MODE_KEY = "privileged_mode"

        /** Public key id for [getPairingRefusals], so Home's "Pairing expired" card can follow it live. */
        const val PAIRING_REFUSALS_KEY = "pairing_refusals"

        /**
         * Range for the randomly-chosen loopback ADB port ([getLoopbackAdbPort]). Deliberately an
         * uncommon high range: above the ephemeral/registered clutter, and NOT the well-known adb
         * 5555, the adb-server 5037, or the emulator 5554–5585 band.
         */
        private const val LOOPBACK_PORT_MIN = 47000
        private const val LOOPBACK_PORT_MAX = 59999

        /**
         * Marker for the configuration the stored transcription speeds describe
         * ([getRtfCalibrationThreads]).
         *
         * Versioned, because the thread count is not the only part of "this machine" that can move:
         * so can the arithmetic. `_v2` marks ggml being built with per-CPU kernel variants
         * (dotprod/i8mm) instead of the plain ARMv8 baseline, which made transcription about 1.2x
         * faster on the phones that have them. Bump the suffix on any change of that kind. Leaving
         * it alone would keep every factor measured under the old kernels and quote a pessimistic
         * estimate on every phone that had ever transcribed anything.
         *
         * An old marker needs no migration: it starts with the same prefix as the speeds, so the
         * sweep in [setRtfCalibrationThreads] removes it along with them.
         */
        private const val RTF_CALIBRATION_KEY = "transcription_rtf_threads_v2"

        /**
         * Deliberately NOT the old "transcription_rtf_" prefix.
         *
         * What is stored under it changed meaning: it is now work time over *billable* audio, with
         * the model load charged separately, where it used to be whole-run time over raw audio
         * length. Reading an old value as a new one would be wrong — and on the phones that hit
         * issue #26 the old value is an absurd number that would take a dozen runs to average away.
         * A new prefix retires those quietly, and the first run after updating measures afresh.
         */
        private const val RATE_PREFIX = "transcription_rate_v2_"
        private const val LOAD_PREFIX = "transcription_load_v2_"
        private const val LEGACY_RATE_PREFIX = "transcription_rtf_"
    }

    /**
     * Single source of truth for all default settings values.
     * These value are the default app settings.
     */
    object DefaultsValue {
        // --- Onboarding & Legal ---
        const val DISCLAIMER_ACCEPTED = false
        // Whether the one-time post-onboarding setup wizard has been completed. Default false so the
        // wizard is shown once after permissions are granted, before the user reaches Home.
        const val WIZARD_COMPLETED = false

        // --- Storage & General ---
        val RECORDING_FOLDER_URI: String? = null
        const val VIBRATION_ENABLED = true
        
        // --- Automation ---
        // True keeps CallVault's behaviour for carrier calls exactly as it has always been: record
        // when the rules below say so, otherwise offer a Record button. False is the opt-in
        // "app calls only" mode — no recording AND no standby notification for phone calls.
        const val CARRIER_RECORDING_ENABLED = true
        const val AUTO_RECORD_INCOMING = false
        const val AUTO_RECORD_OUTGOING = false
        const val RECORD_FROM_ANSWER = false

        // --- Keep or delete after the call ---
        // KEEP is how CallVault has always behaved; asking is opted into. The other two only matter once
        // the user has chosen ASK, so their defaults are the gentlest ones: a notification, and keep.
        val AFTER_CALL_MODE = AfterCallMode.KEEP
        val AFTER_CALL_ASK_STYLE = AfterCallAskStyle.NOTIFICATION
        val AFTER_CALL_UNANSWERED = AfterCallUnanswered.KEEP
        
        // --- Filters & Contacts ---
        const val IGNORE_ANONYMOUS_INCOMING = false
        const val IGNORE_CROSS_COUNTRY_INCOMING = false
        const val IGNORE_CROSS_COUNTRY_OUTGOING = false
        val IGNORE_CONTACTS_MODE_INCOMING = IgnoreContactsMode.NONE
        val IGNORE_CONTACTS_MODE_OUTGOING = IgnoreContactsMode.NONE
        val IGNORED_CONTACTS_INCOMING = emptySet<String>()
        val IGNORED_CONTACTS_OUTGOING = emptySet<String>()
        val RECORD_ONLY_CONTACTS_INCOMING = emptySet<String>()
        val RECORD_ONLY_CONTACTS_OUTGOING = emptySet<String>()
        
        // --- Developer & Debug ---
        const val LOGGING_ENABLED = false
        const val DEBUG_ENABLED = false
        const val DEBUG_CALLER_NUMBER = ""
        const val DEVELOPER_MODE_UNLOCKED = false
        
        // --- Storage Routing ---
        val STORAGE_TARGET = StorageTarget.LOCAL.key
        val DRIVE_FOLDER_URI: String? = null

        // --- Sync Schedule (cloud copy cadence) ---
        // IMMEDIATE (default) keeps the per-recording copy behaviour; DAILY/WEEKLY batch the copy via a
        // periodic sweep at SYNC_TIME_HOUR:SYNC_TIME_MINUTE (WEEKLY also on SYNC_DAY_OF_WEEK).
        val SYNC_SCHEDULE_MODE = SyncScheduleMode.IMMEDIATE.key
        const val SYNC_TIME_HOUR = 2          // 0-23
        const val SYNC_TIME_MINUTE = 0        // 0-59

        // Master recording switch (layered on top of the per-type carrier/VoIP settings). ACTIVE = record.
        val RECORDING_STATE = RecordingState.ACTIVE.key
        const val SYNC_DAY_OF_WEEK = 2        // java.util.Calendar: SUNDAY=1..SATURDAY=7 (2 = Monday)

        // --- Transcription (on-device speech to text) ---
        // MANUAL (default) transcribes only what the user taps. AUTOMATIC sweeps everything not yet
        // transcribed at TRANSCRIPTION_HOUR:TRANSCRIPTION_MINUTE. Manual is the default because a
        // transcription costs roughly the call's own duration in CPU, which is not something to start
        // doing to someone's phone unasked. Charging is required by default for the same reason.
        val TRANSCRIPTION_MODE = TranscriptionMode.MANUAL.key
        const val TRANSCRIPTION_HOUR = 2       // 0-23, device local time
        const val TRANSCRIPTION_MINUTE = 0     // 0-59
        const val TRANSCRIPTION_REQUIRES_CHARGING = true
        // How many recordings one automatic run takes on. 0 means no limit. Configurable because the
        // right answer depends entirely on call length: 25 short calls is a quick sweep, 25 long ones
        // is most of a night.
        const val TRANSCRIPTION_BATCH_LIMIT = 25
        const val TRANSCRIPTION_CONFIRM_BEFORE_RUN = true
        // Whether the summariser's requirements are shown before the download. On by default: it is
        // 3.5 GB and about the same again in memory, and someone should be told before they start.
        const val SUMMARY_CONFIRM_REQUIREMENTS = true
        val TRANSCRIPTION_MODEL_ID = TranscriptionModel.DEFAULT.id
        // The phone's own language, and auto-detect (null) only when the app does not offer it.
        //
        // Not a constant, because the right default is the one this phone is set to. It used to be a
        // flat null, which meant every install transcribed on auto-detect until someone went looking
        // for the setting — and auto-detect does not fail loudly, it returns Hebrew spelled out in
        // Latin letters, with the whole call as one segment. Naming the language outright is more
        // reliable, so the app names it rather than leaving it blank.
        //
        // Null still means genuine detection where it survives: our JNI sets whisper's
        // detect_language whenever no language is given, rather than falling back to English the way
        // upstream's JNI does.
        val TRANSCRIPTION_LANGUAGE: String? get() = TranscriptionLanguageChoice.defaultLanguage()

        // Standalone: one app, no dependency on anything else being installed — the project's whole
        // premise. An install that predates Shizuku support has no stored value and must land here.
        val PRIVILEGED_MODE: String = PrivilegedMode.STANDALONE.key

        // Off: one language for every call is the right assumption for most phones, and an extra
        // dialog between a tap and its result is a cost worth paying only by people who take calls in
        // more than one language.
        const val TRANSCRIPTION_ASK_LANGUAGE = false

        // Every SIM. A default that named a slot would stop transcribing half of someone's calls
        // on the upgrade that introduced the setting (issue #81).
        const val TRANSCRIPTION_AFTER_CALL_SIM = "all"

        // --- Retention (auto-delete old recordings) ---
        // Delete recordings older than N days. 0 = keep forever (OFF). Applied per copy: device copies
        // use RETENTION_LOCAL_DAYS, Drive copies use RETENTION_DRIVE_DAYS. When RETENTION_LINKED is true
        // the UI shows one selector that writes both to the same value. Defaults to OFF so nothing is
        // ever deleted until the user explicitly opts in.
        const val RETENTION_LINKED = true
        // Off. A default that discarded would silently start deleting recordings for everyone who
        // upgrades, and the calls it would take are exactly the ones nobody would notice going.
        // Off. It puts a second file in the user's folder for every call — a visible change to
        // something they look at — and it only earns its keep for someone using a tool that reads it.
        const val WRITE_METADATA_FILE = false
        const val SHOW_SIM_LABEL = false
        const val WRITE_TRANSCRIPT_SIDECAR = false
        // Off as the read default, so no existing install changes; a NEW install gets ON written at first start (HideRecordingsDefault, E1).
        const val HIDE_RECORDINGS = false
        // Off (G16 §4.2, #343): a file another app put in the recording folder is not uploaded until the user says so.
        const val BACKUP_OTHER_AUDIO = false
        // Off (G16 §4.1): today's behaviour, any network that is not roaming.
        const val DRIVE_WIFI_ONLY = false
        // Off. Issue #51 asked for it off by default: matching app calls by a notification's name is
        // looser than matching a number, and a wrong match skips a call for good.
        const val VOIP_APPLY_IGNORED_CONTACTS = false

        const val MIN_DURATION_SECONDS = 0

        // No cap. Like the retention period beside it, a shipped default that deleted would take
        // recordings from everyone who upgrades without ever having asked for it.
        const val STORAGE_CAP_BYTES = 0L

        const val RETENTION_LOCAL_DAYS = 0
        const val RETENTION_DRIVE_DAYS = 0
        // Daily sweep time, in the device's LOCAL time zone (so e.g. "00:00" means local midnight
        // wherever the user is). The schedule is re-anchored to local time on app start and on a
        // time-zone change.
        const val RETENTION_TIME_HOUR = 3      // 0-23
        const val RETENTION_TIME_MINUTE = 30   // 0-59

        // --- ADB (embedded wireless-debugging transport) ---
        // Whether the user has completed the one-time ADB pairing. Persisted so onboarding is
        // not shown again on every launch (a live connection only exists per-process).
        const val ADB_PAIRED = false

        // --- In-app updates ---
        // Check for new GitHub releases (a tiny daily JSON query). ON by default; a found update
        // surfaces as a Home banner + notification and installs only on an explicit user tap.
        const val UPDATE_CHECK_ENABLED = true

        // --- Persistent recorder server (CallVault Plan 5) ---
        // OFF by default: when false the existing local recording path runs unchanged. When true the
        // recording layer drives the detached privileged daemon (RecorderServer) over binder instead.
        const val PERSISTENT_SERVER_ENABLED = false

        // WD policy for persistent-server mode. false (default) = keep Wireless debugging ON (safer,
        // matches the legacy behaviour). true = turn WD OFF once the daemon's binder is connected and
        // re-enable it only transiently to (re)launch the daemon — the persistent-server payoff.
        const val WD_DISABLE_WHEN_IDLE = false

        // --- Resilient recording (audio-capture handoff, Option B) ---
        // OFF by default: the recording path is byte-identical to the daemon-mode default. When true and
        // the source is handoff-compatible, the daemon hands its live AudioRecord to the app, which reads
        // the ring + encodes — so a recording SURVIVES the daemon being killed mid-call.
        const val HANDOFF_PERSIST_ENABLED = false
        const val VOIP_RECORDING_ENABLED = false
        // True = the loopback capture policy is armed whenever carrier recording is on (Android 14+), so a Wi-Fi call whose far side is missing from the call
        // source can be recorded with both sides (G02-D3, D3-1). False = the user's opt-out: such a call stays one-sided and is declared so.
        const val WIFI_BOTH_SIDES = true
        // True = start an app call's recording by itself, which is what VoIP recording has always
        // done. False = detect the call and offer a Record button instead. Only consulted when
        // VOIP_RECORDING_ENABLED is on.
        const val VOIP_AUTO_START = true

        // --- Audio/Scrcpy Quality ---
        val AUDIO_SOURCE = ScrcpyAudioSource.VOICE_CALL.cliKey
        val AUDIO_CODEC = ScrcpyAudioCodec.OPUS.cliKey

        val AUDIO_BITRATE = ScrcpyAudioCodec.OPUS.defaultBitRate

        // Keep each side of a call on its own channel (#74). Off by default: the delivered file stays
        // mono as it has since v1.4.4. When on, the capture's stereo is encoded at the stereo floor
        // (see StereoBitRate) so neither side is starved.
        const val RECORD_STEREO = false

        // --- File Naming ---
        const val FILE_NAME_TEMPLATE = "{date}_{direction}_{contact_name}"

        // --- UI & Appearance ---
        val THEME_MODE = ThemeMode.SYSTEM
        // On by default since 2.5.2 (BabApps item 131). Only affects a phone that has no stored choice:
        // a user who switched it on or off keeps that value. Android 11 and older ignore it (Theme.kt).
        const val DYNAMIC_COLOR = true
        const val SHOW_TOASTS = true
    }

    /**
     * Enum containing all SharedPreferences keys to prevent string typos.
     * Add new keys here when adding new settings.
     */
    enum class Key(val id: String) {
        /** What the stuck-microphone heal last failed at, see MicHealProblem.encode. */
        MIC_HEAL_PROBLEM("mic_heal_problem"),
        // --- Onboarding & Legal ---
        DISCLAIMER_ACCEPTED("disclaimer_accepted"),
        WIZARD_COMPLETED("wizard_completed"),

        // What the last real `pm grant` from the shell showed, for phones whose OEM refuses it. Remembered
        // because most OEMs state it nowhere readable — see [ShellGrantGate].
        SHELL_GRANT_STATE("shell_grant_state"),

        // Whether the user has long-pressed the Telegram card away into the top bar. Their choice, so
        // it persists; a card they have already acted on should not keep asking.
        COMMUNITY_TUCKED("community_tucked"),

        // --- Storage & General ---
        RECORDING_FOLDER_URI("recording_folder_uri"),
        VIBRATION_ENABLED("vibration_enabled"),

        // --- Storage Routing ---
        STORAGE_TARGET("storage_target"),
        DRIVE_FOLDER_URI("drive_folder_uri"),

        // --- Master recording switch ---
        RECORDING_STATE("recording_state"),

        // --- Sync Schedule ---
        SYNC_SCHEDULE_MODE("sync_schedule_mode"),
        SYNC_TIME_HOUR("sync_time_hour"),
        SYNC_TIME_MINUTE("sync_time_minute"),
        SYNC_DAY_OF_WEEK("sync_day_of_week"),

        // --- Transcription ---
        TRANSCRIPTION_MODE("transcription_mode"),
        TRANSCRIPTION_HOUR("transcription_hour"),
        TRANSCRIPTION_MINUTE("transcription_minute"),
        TRANSCRIPTION_REQUIRES_CHARGING("transcription_requires_charging"),
        TRANSCRIPTION_BATCH_LIMIT("transcription_batch_limit"),
        TRANSCRIPTION_CONFIRM_BEFORE_RUN("transcription_confirm_before_run"),
        SUMMARY_CONFIRM_REQUIREMENTS("summary_confirm_requirements"),
        SUMMARY_LANGUAGE("summary_language"),
        TRANSCRIPTION_MODEL_ID("transcription_model_id"),
        TRANSCRIPTION_LANGUAGE("transcription_language"),
        TRANSCRIPTION_ASK_LANGUAGE("transcription_ask_language"),
        /** "all", "sub:<id>", "icc:<id>", or a legacy slot. A stored "none" reads as all. See [getTranscriptionAutoSim]. */
        // Device-only, deliberately NOT in EXPORTABLE_KEYS: the stored sub:/icc: id names a SIM on THIS phone, and an
        // imported one could silently pick a different SIM on another phone.
        TRANSCRIPTION_AFTER_CALL_SIM("transcription_after_call_sim"),
        // Where calls are written out (#48). Device-only, deliberately NOT in EXPORTABLE_KEYS: the key
        // they need is not exported, and agreeing to send call audio is this phone owner's decision.
        TRANSCRIPTION_SERVICE("transcription_service"),
        TRANSCRIPTION_CLOUD_MOBILE_DATA("transcription_cloud_mobile_data"),
        TRANSCRIPTION_CLOUD_CONSENT("transcription_cloud_consent"),
        TRANSCRIPTION_CUSTOM_BASE_URL("transcription_custom_base_url"),
        TRANSCRIPTION_CUSTOM_MODEL("transcription_custom_model"),
        // W3-G13 §2.5/§17.6: the user's OK to send over plain http to the custom URL's host, per network (salted keys, never a
        // BSSID). Device-only, deliberately NOT in EXPORTABLE_KEYS: an OK is about this phone's networks. Void when the host changes.
        TRANSCRIPTION_CUSTOM_HTTP_CONSENT_HOST("transcription_custom_http_consent_host"),
        TRANSCRIPTION_CUSTOM_HTTP_CONSENT_NETWORKS("transcription_custom_http_consent_networks"),
        PRIVILEGED_MODE("privileged_mode"),
        /** W3-G05 §14.3: the versionCode of the last Shizuku host this app accepted a binder from. Device-only state, never exported. */
        SHIZUKU_HOST_VERSION("shizuku_host_version"),
        /** Which switches *CallVault* turned off for the current mode, so a round trip can undo it. */
        MODE_AUTO_DISABLED("mode_auto_disabled"),
        SPEAKER_MAP_OVERRIDE("speaker_map_override"),
        /** The app-call family's own answer (G10 §6.4, #320): app calls put the user on channel A by construction. */
        SPEAKER_MAP_OVERRIDE_APP("speaker_map_override_app"),
        SPEAKER_MAP_CONFIRMED("speaker_map_confirmed"),
        /** The app-call family's own "the user has looked" (review G10-D r1): one answer per family. */
        SPEAKER_MAP_CONFIRMED_APP("speaker_map_confirmed_app"),
        APP_LOCK_ENABLED("app_lock_enabled"),
        ALLOW_SCREENSHOTS("allow_screenshots"),

        // --- Retention ---
        RETENTION_LINKED("retention_linked"),
        WRITE_METADATA_FILE("write_metadata_file"),
        SHOW_SIM_LABEL("show_sim_label"),
        WRITE_TRANSCRIPT_SIDECAR("write_transcript_sidecar"),
        HIDE_RECORDINGS("hide_recordings"),
        // G16 §4.2: "Also back up other audio in this folder" (exported), its Drive-only confirmation (device-only, pinned to the target
        // and both folder URIs) and the foreign count of the last backup run with its time (state, refreshed by every sweep).
        BACKUP_OTHER_AUDIO("backup_other_audio"),
        // G16 §4.1: "Back up to Drive only on unmetered Wi-Fi" (exported) and the last start of a Drive job under that rule (state).
        DRIVE_WIFI_ONLY("drive_wifi_only"),
        UNMETERED_SEEN_AT("drive_unmetered_seen_at"),
        BACKUP_OTHER_AUDIO_DRIVE_CONFIRMED("backup_other_audio_drive_confirmed"),
        FOREIGN_AUDIO_COUNT("foreign_audio_count"),
        FOREIGN_AUDIO_COUNT_AT("foreign_audio_count_at"),
        NOMEDIA_CREATED_BY_US("nomedia_created_by_us"),
        VOIP_EXCLUDED_PACKAGES("voip_excluded_packages"),
        VOIP_USER_CALL_APPS("voip_user_call_apps"),
        VOIP_APPLY_IGNORED_CONTACTS("voip_apply_ignored_contacts"),
        MIN_DURATION_SECONDS("min_duration_seconds"),
        STORAGE_CAP_BYTES("storage_cap_bytes"),
        RETENTION_LOCAL_DAYS("retention_local_days"),
        RETENTION_DRIVE_DAYS("retention_drive_days"),
        RETENTION_TIME_HOUR("retention_time_hour"),
        RETENTION_TIME_MINUTE("retention_time_minute"),
        // #539 trash bin (part C). Read through data/trash/PreferencesTrashSettings, which maps an unreadable value to the safe default.
        TRASH_KEEP_DAYS("trash_keep_days"),
        DELETE_DEFAULT("delete_default"),

        // --- ADB ---
        ADB_PAIRED("adb_paired"),
        ADB_PAIRED_UNPROVEN("adb_paired_unproven"),
        PAIRING_REFUSALS(PAIRING_REFUSALS_KEY),
        LOOPBACK_ADB_PORT("loopback_adb_port"),
        ADB_LAST_CONNECT_PORT("adb_last_connect_port"),
        OFFLINE_RECORDING_ENABLED("offline_recording_enabled"),
        KEEP_ORIGINALS_AFTER_MERGE("keep_originals_after_merge"),

        // --- In-app updates ---
        UPDATE_CHECK_ENABLED("update_check_enabled"),
        AVAILABLE_UPDATE_TAG("available_update_tag"),
        AVAILABLE_UPDATE_SIZE("available_update_size"),
        PENDING_UPDATE_TAG("pending_update_tag"),
        ABANDONED_UPDATE_SESSIONS("abandoned_update_sessions"),
        LAST_NOTIFIED_UPDATE_TAG("last_notified_update_tag"),
        UPDATE_NOTICE_OWN_ID_ADOPTED("update_notice_own_id_adopted"),
        UPDATE_POPUP_SHOWN_TAG("update_popup_shown_tag"),
        OUTGOING_CALLS_PERMISSION_ASKED("outgoing_calls_permission_asked"),
        LAST_UPDATE_CHECK_MILLIS("last_update_check_millis"),
        UPDATE_INSTALL_CONSENT("update_install_consent"),
        UPDATE_READY_PENDING("update_ready_pending"),
        LAST_SEEN_VERSION_CODE("last_seen_version_code"),
        UPDATE_SUCCESS_BANNER_VERSION("update_success_banner_version"),
        WHATS_NEW_SEEN_VERSION("whats_new_seen_version"),
        USB_DEFAULT_MODE("usb_default_mode"),
        UPDATE_SOURCE_OVERRIDE_URL("update_source_override_url"),

        // --- Persistent recorder server (CallVault Plan 5) ---
        PERSISTENT_SERVER_ENABLED("persistent_server_enabled"),
        WD_DISABLE_WHEN_IDLE("wd_disable_when_idle"),
        HANDOFF_PERSIST_ENABLED("handoff_persist_enabled"),
        VOIP_RECORDING_ENABLED("voip_recording_enabled"),
        VOIP_AUTO_START("voip_auto_start"),
        WIFI_BOTH_SIDES("wifi_both_sides"),
        
        // --- Automation ---
        CARRIER_RECORDING_ENABLED("carrier_recording_enabled"),
        AUTO_RECORD_INCOMING("auto_record_incoming"),
        AUTO_RECORD_OUTGOING("auto_record_outgoing"),
        RECORD_FROM_ANSWER("record_from_answer"),
        CALL_WATCH_ENABLED("call_watch_enabled"), // design 2026-12-10 §5.17: the call watch's switch; device-only (not exported), ON by default (owner 2026-12-10)
        AFTER_CALL_MODE("after_call_mode"),
        AFTER_CALL_ASK_STYLE("after_call_ask_style"),
        AFTER_CALL_UNANSWERED("after_call_unanswered"), AFTER_CALL_UNANSWERED_HOURS("after_call_unanswered_hours"), AFTER_CALL_BACKUP_WHILE_WAITING("after_call_backup_while_waiting"), AFTER_CALL_ASK_ON_OPEN("after_call_ask_on_open"),
        
        // --- Filters & Contacts ---
        IGNORE_ANONYMOUS_INCOMING("ignore_anonymous_incoming"),
        IGNORE_CROSS_COUNTRY_INCOMING("ignore_cross_country_incoming"),
        IGNORE_CROSS_COUNTRY_OUTGOING("ignore_cross_country_outgoing"),
        IGNORE_CONTACTS_MODE_INCOMING("ignore_contacts_mode_incoming"),
        IGNORE_CONTACTS_MODE_OUTGOING("ignore_contacts_mode_outgoing"),
        IGNORED_CONTACTS_INCOMING("ignored_contacts_incoming"),
        IGNORED_CONTACTS_OUTGOING("ignored_contacts_outgoing"),
        RECORD_ONLY_CONTACTS_INCOMING("record_only_contacts_incoming"),
        RECORD_ONLY_CONTACTS_OUTGOING("record_only_contacts_outgoing"),
        
        // --- Developer & Debug ---
        LOGGING_ENABLED("logging_enabled"),
        // Legacy (BabApps #434): the two flags moved into WdLedger; the keys stay so an old value is still there for its one-time migration.
        WD_ENABLED_BY_US("wd_enabled_by_us"),
        WD_TURNED_OFF_BY_USER("wd_turned_off_by_user"),
        WD_ENFORCED("wd_enforced"),
        WD_AUTO_APPROVE_NETWORK("wd_auto_approve_network"),
        WD_APPROVED_AP_KEYS("wd_approved_ap_keys"),
        WD_AP_KEY_SALT("wd_ap_key_salt"),
        WD_NEVER_TURN_OFF("wd_never_turn_off"),
        // BabApps #124 (G04-E): "Wireless debugging only during calls", the third key of the Wireless debugging choice.
        WD_DURING_CALLS("wd_during_calls"),
        // "Stay paired for good?" (device-only, not exported): the answer, and the Android limit value we replaced.
        KEEP_PAIRED_ANSWER("keep_paired_answer"),
        KEEP_PAIRED_ORIGINAL_MS("keep_paired_original_ms"),
        LOG_PSEUDONYM_SALT("log_pseudonym_salt"),
        LOGCAT_RING_PREVIOUS_KIB("logcat_ring_previous_kib"),
        DEBUG_ENABLED("debug_enabled"),
        DEBUG_CALLER_NUMBER("debug_caller_number"),
        // Retired test switches (BabApps item 126): no UI, nothing reads them; only clearRetiredTestSwitches()
        // names them. Kept so a revert of the removal finds the same keys (docs/dev-notes/rollback/item-126-test-switches.md).
        DEBUG_SKIP_MDNS_CONNECT("debug_skip_mdns_connect"),
        DEBUG_FORCE_WIFI_ROUTE("debug_force_wifi_route"),
        DEVELOPER_MODE_UNLOCKED("developer_mode_unlocked"),
        
        // --- Audio/Scrcpy Quality ---
        AUDIO_SOURCE("audio_source"),
        AUDIO_CODEC("audio_codec"),
        AUDIO_BITRATE("audio_bitrate"),
        RECORD_STEREO("record_stereo"),

        // --- File Naming ---
        FILE_NAME_TEMPLATE("file_name_template"),

        // --- UI & Appearance ---
        THEME_MODE("theme_mode"),
        DYNAMIC_COLOR("dynamic_color"),
        SHOW_TOASTS("show_toasts"),

        // The section of Home the user was last in. Absent until they have been somewhere, which is
        // a state with its own meaning — see HomeSection.opening — so there is no DefaultsValue entry.
        LAST_HOME_SECTION("last_home_section"),

        // BabApps item 133: the section the app opens on (a HomeSection key). Absent means the hub.
        START_PAGE("start_page"),

        // G11-B (#428 part 4): the Home "filter by app" choice, a CallOrigin key. Device-only, deliberately NOT in EXPORTABLE_KEYS:
        // it names apps installed on THIS phone. Absent means every origin.
        HOME_APP_FILTER("home_app_filter"),

        // The language chosen in Settings > Language as a BCP-47 tag, mirrored here because below Android 13
        // AppCompat knows it only after an activity has loaded it (review C143). Absent = follow the phone.
        // Device-only (not in EXPORTABLE_KEYS): the system, not this copy, is the truth on Android 13+.
        APP_LANGUAGE_TAG("app_language_tag"),

        // Unused since the classic Settings screen was removed (docs/dev-notes/rollback/classic-settings-removal.md):
        // kept so a revert of the classic-screen removal restores users' choice. Device-only (not in EXPORTABLE_KEYS).
        CLASSIC_SETTINGS_SCREEN("classic_settings_screen"),

        // The transcript reader's "Follow playback" switch (#27). A remembered view choice, like a sort
        // order: device-only and not a Settings row.
        TRANSCRIPT_FOLLOW_PLAYBACK("transcript_follow_playback"),

        // BabApps item 115: the time of the newest user stop (Active apps -> Stop) already told to the user, by
        // notification and by Home card. State, not settings: device-only, not exported, no Settings row.
        STOP_NOTICE_NOTIFIED_AT("stop_notice_notified_at"),
        STOP_NOTICE_CARD_DISMISSED_AT("stop_notice_card_dismissed_at");
    }

    // -------- Nested enums

    /**
     * Controls which contacts are excluded from automatic recording for a given call direction.
     *
     * @param key The lowercase string stored in SharedPreferences.
     */
    enum class IgnoreContactsMode(val key: String) {
        /** Record all contacts; ignore no one. */
        NONE("none"),
        /** Skip recording for all numbers that appear in the device's Contacts. */
        ALL("all"),
        /** Skip recording only for the numbers explicitly added to the ignore list. */
        SELECTED("selected"),
        /**
         * Record automatically ONLY the numbers on a separate "record only" list; every other call is
         * offered with the Record button instead (user request, 2026-09-27). Its own list, so switching
         * between this and [SELECTED] can never silently invert what a list means.
         */
        ONLY_SELECTED("only_selected");

        companion object {
            /**
             * Parses a key string back into an enum constant.
             *
             * An unknown key reads as [NONE] (record everyone) and is logged: a value written by another
             * build or an imported file must never crash a call decision (review C84), and the default is
             * the one that cannot silently skip a call.
             *
             * @param key The string stored in SharedPreferences.
             * @return The matching [IgnoreContactsMode], or [NONE] if unrecognized.
             */
            fun fromKey(key: String?): IgnoreContactsMode =
                entries.firstOrNull { it.key == key } ?: run {
                    AppLogger.w("CV:AppPreferences", SafeLine.of(LibraryLines.PREFS_UNKNOWN_IGNORE_MODE, Arg.key(key.orEmpty())).render())
                    NONE
                }
        }
    }

    /**
     * Controls the app theme.
     *
     * @param key The lowercase string.
     */
    enum class ThemeMode(val key: String) {
        SYSTEM("system"), LIGHT("light"), DARK("dark");
        companion object {
            /**
             * Parses a key string back into an enum constant.
             *
             * An unknown key reads as [SYSTEM] and is logged: a value written by another build or an
             * imported file must never crash the app at start (review C84).
             *
             * @param key The string stored in SharedPreferences.
             * @return The matching [ThemeMode], or [SYSTEM] if unrecognized.
             */
            fun fromKey(key: String?): ThemeMode =
                entries.firstOrNull { it.key == key } ?: run {
                    AppLogger.w("CV:AppPreferences", SafeLine.of(LibraryLines.PREFS_UNKNOWN_THEME_MODE, Arg.key(key.orEmpty())).render())
                    SYSTEM
                }
        }
    }

    /**
     * What happens to a recording when the call ends (keep-or-delete, 2026-11-06).
     *
     * Unlike the older enums, an unknown key falls back to [KEEP] instead of throwing: settings import
     * writes strings without validating them, and the safe reading of a value we do not understand is
     * the one that never loses a recording.
     */
    enum class AfterCallMode(val key: String) {
        /** Keep every recording, as CallVault always has. */
        KEEP("keep"),
        /** Ask "keep or delete?" after each recorded call; hand-offs wait for the answer. */
        ASK("ask");

        companion object {
            fun fromKey(key: String?): AfterCallMode = entries.firstOrNull { it.key == key } ?: KEEP
        }
    }

    /**
     * How the after-call question is asked when [AfterCallMode.ASK] is on. The notification is posted
     * either way; [POPUP] adds a window over the screen when the overlay permission allows it.
     */
    enum class AfterCallAskStyle(val key: String) {
        NOTIFICATION("notification"),
        POPUP("popup");

        companion object {
            fun fromKey(key: String?): AfterCallAskStyle = entries.firstOrNull { it.key == key } ?: NOTIFICATION
        }
    }

    /** What happens to a recording whose after-call question was never answered. */
    enum class AfterCallUnanswered(val key: String) {
        KEEP("keep"),
        DELETE_AFTER_24H("delete_after_24h"), WAIT("wait"); // WAIT = "Keep asking": only valid while backup of waiting calls is on (AfterCallPolicy.effectiveChoice)

        companion object {
            fun fromKey(key: String?): AfterCallUnanswered = entries.firstOrNull { it.key == key } ?: KEEP
        }
    }

    // -------- SharedPreferences instance

    private val appContext: Context = context.applicationContext ?: context

    /** The application context, for the always-on line of a settings import (G12-A2). */
    internal fun logContext(): Context = appContext

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * Registers a change listener so callers can react the instant a preference is written from
     * another component (e.g. a background worker setting [AVAILABLE_UPDATE_TAG_KEY]). Callers MUST
     * [unregisterChangeListener] to avoid leaks. The listener receives the changed key id; compare
     * against the public key constants (e.g. [AVAILABLE_UPDATE_TAG_KEY]).
     */
    fun registerChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.registerOnSharedPreferenceChangeListener(listener)

    fun unregisterChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(listener)

    // -------- Helpers to simplify reading/writing

    // The getters meet a value of another type when an old or foreign settings import stored one (2.5.1 wrote whatever a file
    // declared): SharedPreferences throws on that, and a throw on the call path stops recording. So each getter asks
    // UnreadableSettings for the unambiguous reading or the value that keeps more (G09-A, design §3.3). No I/O, no log line.
    private fun getBoolean(key: Key, default: Boolean = false) =
        try { prefs.getBoolean(key.id, default) } catch (_: ClassCastException) { UnreadableSettings.bool(key.id, prefs.all[key.id], default) }
    private fun setBoolean(key: Key, value: Boolean) = prefs.edit { putBoolean(key.id, value) }

    private fun getString(key: Key, default: String? = null) =
        try { prefs.getString(key.id, default) } catch (_: ClassCastException) { UnreadableSettings.string(key.id, prefs.all[key.id], default) }
    private fun setString(key: Key, value: String?) = prefs.edit { putString(key.id, value) }

    private fun getInt(key: Key, default: Int = 0) =
        try { prefs.getInt(key.id, default) } catch (_: ClassCastException) { UnreadableSettings.int(key.id, prefs.all[key.id], default) }
    private fun setInt(key: Key, value: Int) = prefs.edit { putInt(key.id, value) }

    private fun getLong(key: Key, default: Long = 0L) =
        try { prefs.getLong(key.id, default) } catch (_: ClassCastException) { UnreadableSettings.long(key.id, prefs.all[key.id], default) }
    private fun setLong(key: Key, value: Long) = prefs.edit { putLong(key.id, value) }

    private fun getStringSet(key: Key, default: Set<String> = emptySet()): Set<String> =
        try { prefs.getStringSet(key.id, default)?.toSet().orEmpty() } catch (_: ClassCastException) { UnreadableSettings.set(key.id, prefs.all[key.id], default) }
    private fun setStringSet(key: Key, value: Set<String>) = prefs.edit { putStringSet(key.id, value) }

    // ==========================================
    // -------- Accessors (By Category) ---------
    // ==========================================

    // -------- Onboarding & Disclaimer --------

    /** Checks if the user has accepted the disclaimer. */
    fun isDisclaimerAccepted() = getBoolean(Key.DISCLAIMER_ACCEPTED, DefaultsValue.DISCLAIMER_ACCEPTED)
    
    /** Sets whether the user has accepted the disclaimer. */
    fun setDisclaimerAccepted(accepted: Boolean) = setBoolean(Key.DISCLAIMER_ACCEPTED, accepted)

    /** Whether the Telegram invite has been tucked into the top bar (long-press) instead of the hub grid. */
    fun isCommunityTucked() = getBoolean(Key.COMMUNITY_TUCKED, false)
    fun setCommunityTucked(tucked: Boolean) = setBoolean(Key.COMMUNITY_TUCKED, tucked)

    /** What the last self-grant attempt over the ADB shell showed ([ShellGrantGate.ShellGrantState] name), or null. */
    fun getShellGrantState(): String? = getString(Key.SHELL_GRANT_STATE)

    /** Records what a self-grant attempt showed, so a screen can explain a refusal that happened minutes ago. */
    fun setShellGrantState(state: String) = setString(Key.SHELL_GRANT_STATE, state)

    /** Whether the one-time post-onboarding setup wizard has been completed. */
    fun isWizardCompleted() = getBoolean(Key.WIZARD_COMPLETED, DefaultsValue.WIZARD_COMPLETED)

    /** Marks the one-time setup wizard as completed (set on the wizard's Finish step). */
    fun setWizardCompleted(enabled: Boolean) = setBoolean(Key.WIZARD_COMPLETED, enabled)

    /** Whether the one-time ADB wireless-debugging pairing has been completed. */
    fun isAdbPaired() = getBoolean(Key.ADB_PAIRED, DefaultsValue.ADB_PAIRED)

    /** Marks the one-time ADB pairing as completed (set after the first successful connection). */
    fun setAdbPaired(paired: Boolean) {
        setBoolean(Key.ADB_PAIRED, paired)
        // A connect that worked proves the pairing: whatever was waiting for that proof is settled (BabApps G04-C).
        if (paired) setBoolean(Key.ADB_PAIRED_UNPROVEN, false)
    }

    /** `pair()` returned true but no connect has worked since: the pairing is claimed, not proven. See [com.baba.callvault.integrations.adb.PairingProof]. */
    fun isAdbPairedUnproven() = getBoolean(Key.ADB_PAIRED_UNPROVEN, false)

    fun setAdbPairedUnproven(unproven: Boolean) = setBoolean(Key.ADB_PAIRED_UNPROVEN, unproven)

    /** Wireless-debugging pairing refusals in a row; see [com.baba.callvault.integrations.adb.PairingLoss]. */
    fun getPairingRefusals() = getInt(Key.PAIRING_REFUSALS, 0)

    fun setPairingRefusals(refusals: Int) = setInt(Key.PAIRING_REFUSALS, refusals)

    /** The answer to "Stay paired for good?"; see [com.baba.callvault.integrations.adb.KeepPaired]. */
    fun getKeepPairedAnswer(): com.baba.callvault.integrations.adb.KeepPairedAnswer =
        com.baba.callvault.integrations.adb.KeepPairedAnswer.entries.firstOrNull { it.name == getString(Key.KEEP_PAIRED_ANSWER) }
            ?: com.baba.callvault.integrations.adb.KeepPairedAnswer.NOT_ASKED

    fun setKeepPairedAnswer(answer: com.baba.callvault.integrations.adb.KeepPairedAnswer) =
        setString(Key.KEEP_PAIRED_ANSWER, answer.name)

    /** The pairing time limit CallVault replaced with 0, or null when it never changed it. */
    fun getKeepPairedOriginalMs(): Long? = getLong(Key.KEEP_PAIRED_ORIGINAL_MS, -1L).takeIf { it >= 0L }

    fun setKeepPairedOriginalMs(ms: Long?) =
        if (ms == null) prefs.edit { remove(Key.KEEP_PAIRED_ORIGINAL_MS.id) } else setLong(Key.KEEP_PAIRED_ORIGINAL_MS, ms)

    /**
     * Returns this install's fixed loopback ADB port for the classic `adb tcpip` listener
     * (`127.0.0.1:<port>`), which — unlike Wireless Debugging — survives WiFi-off because loopback
     * is always up. Generated ONCE at random in an uncommon range (deliberately NOT the well-known
     * 5555) on first read and persisted, so it is stable across app updates (SharedPreferences
     * survives in-place same-cert updates) and across reboots (we re-arm adbd with the same number).
     * It resets only on uninstall/clear-data, which also wipes the ADB pairing and forces re-onboard.
     */
    fun getLoopbackAdbPort(): Int {
        val existing = getInt(Key.LOOPBACK_ADB_PORT, 0)
        if (existing in LOOPBACK_PORT_MIN..LOOPBACK_PORT_MAX) return existing
        val port = LOOPBACK_PORT_MIN + java.security.SecureRandom().nextInt(LOOPBACK_PORT_MAX - LOOPBACK_PORT_MIN + 1)
        setInt(Key.LOOPBACK_ADB_PORT, port)
        return port
    }

    /**
     * The Wireless-debugging connect port that last produced a working connection, or null (issue #65).
     *
     * Tried before mDNS, and the middle of the loopback search when mDNS finds nothing. adbd keeps its port
     * until Wireless debugging or adbd restarts, so it is usually right; when it is not, the probe is
     * refused at once. Device state, so never exported.
     */
    fun getLastAdbConnectPort(): Int? = getInt(Key.ADB_LAST_CONNECT_PORT, 0).takeIf { it in 1..65_535 }

    fun setLastAdbConnectPort(port: Int) = setInt(Key.ADB_LAST_CONNECT_PORT, port)

    /**
     * Whether the user has OPTED IN to "offline recording (no Wi-Fi)" — the loopback `adb tcpip` mode.
     * OFF by default: it opens a local debugging port bound to all interfaces (RSA-key-gated but a real
     * surface), so it's only enabled after an explicit security-warning confirmation. When on,
     * [com.baba.callvault.integrations.adb.AdbShell.ensureConnected] prefers the loopback port so calls
     * record with no Wi-Fi.
     */
    fun isOfflineRecordingEnabled() = getBoolean(Key.OFFLINE_RECORDING_ENABLED, false)

    /** The stuck-microphone heal's last failure ([com.baba.callvault.services.recording.MicHealProblem.encode]); null when none. */
    fun getMicHealProblem(): String? = getString(Key.MIC_HEAL_PROBLEM)

    /** Written with commit(): a process kill right after a failed heal must not lose what the user is to be shown. Call off the main thread. */
    fun setMicHealProblem(value: String?) = prefs.edit(commit = true) {
        if (value.isNullOrEmpty()) remove(Key.MIC_HEAL_PROBLEM.id) else putString(Key.MIC_HEAL_PROBLEM.id, value)
    }

    /** Sets the offline-recording (loopback) opt-in flag. */
    fun setOfflineRecordingEnabled(enabled: Boolean) = setBoolean(Key.OFFLINE_RECORDING_ENABLED, enabled)

    /**
     * Whether merging keeps the calls it was made from.
     *
     * Off by default, so a merge leaves one recording — the point of the feature. Keeping them is
     * safe to offer because it is not what makes un-merge possible: the merged file contains the
     * originals' encoded frames, so un-merge cuts them back out exactly whether or not the separate
     * files are still there. This setting is for people who would rather hold the originals anyway,
     * and it costs roughly double the storage on a merged call.
     */
    fun isKeepOriginalsAfterMerge() = getBoolean(Key.KEEP_ORIGINALS_AFTER_MERGE, false)
    fun setKeepOriginalsAfterMerge(keep: Boolean) = setBoolean(Key.KEEP_ORIGINALS_AFTER_MERGE, keep)

    // -------- Persistent Recorder Server (CallVault Plan 5) --------

    /**
     * Whether the persistent privileged recorder daemon path is enabled. OFF by default: when false the
     * existing local recording pipeline runs unchanged; when true the recording layer drives the
     * detached daemon ([com.baba.callvault.server.RecorderServer]) over binder.
     */
    fun isUpdateCheckEnabled() = getBoolean(Key.UPDATE_CHECK_ENABLED, DefaultsValue.UPDATE_CHECK_ENABLED)
    fun setUpdateCheckEnabled(enabled: Boolean) = setBoolean(Key.UPDATE_CHECK_ENABLED, enabled)

    /** Release tag of a known-newer version (drives the Home banner + notification); null = none. */
    fun getAvailableUpdateTag() = getString(Key.AVAILABLE_UPDATE_TAG)

    /** Advertised APK size of that release in bytes; 0 = unknown (a tag written by an older build). Always written together with the tag. */
    fun getAvailableUpdateSize() = getLong(Key.AVAILABLE_UPDATE_SIZE)

    /** Records the newer release: tag and size in ONE edit, so a reader never sees one without the other (W3-G17 3.2). */
    fun setAvailableUpdate(tag: String, sizeBytes: Long) = prefs.edit {
        putString(Key.AVAILABLE_UPDATE_TAG.id, tag)
        putLong(Key.AVAILABLE_UPDATE_SIZE.id, sizeBytes)
    }

    /** No newer release is known: clears the tag and the size in one edit. */
    fun clearAvailableUpdate() = prefs.edit {
        remove(Key.AVAILABLE_UPDATE_TAG.id)
        remove(Key.AVAILABLE_UPDATE_SIZE.id)
    }

    /** Tag of an update whose install was fired but not yet confirmed; used to report success/failure. */
    fun getPendingUpdateTag() = getString(Key.PENDING_UPDATE_TAG)
    fun setPendingUpdateTag(tag: String?) = setString(Key.PENDING_UPDATE_TAG, tag)

    /** Comma-separated ids of install sessions we abandoned on purpose, newest last (see UpdateInstaller.abandon). */
    fun getAbandonedUpdateSessions() = getString(Key.ABANDONED_UPDATE_SESSIONS)
    fun setAbandonedUpdateSessions(ids: String?) = setString(Key.ABANDONED_UPDATE_SESSIONS, ids)

    /** Last tag the "update available" notification was posted for, so one tag notifies only once. */
    fun getLastNotifiedUpdateTag() = getString(Key.LAST_NOTIFIED_UPDATE_TAG)
    fun setLastNotifiedUpdateTag(tag: String?) = setString(Key.LAST_NOTIFIED_UPDATE_TAG, tag)

    /** Set once the "update available" notice has been re-announced under its own id (review C36). */
    fun isUpdateNoticeOwnIdAdopted() = getBoolean(Key.UPDATE_NOTICE_OWN_ID_ADOPTED, false)
    fun setUpdateNoticeOwnIdAdopted(done: Boolean) = setBoolean(Key.UPDATE_NOTICE_OWN_ID_ADOPTED, done)

    /** The version the update popup was last shown for — so it appears once per version, never nags. */
    fun getUpdatePopupShownTag() = getString(Key.UPDATE_POPUP_SHOWN_TAG)
    fun setUpdatePopupShownTag(tag: String?) = setString(Key.UPDATE_POPUP_SHOWN_TAG, tag)

    /** Whether PROCESS_OUTGOING_CALLS was requested once already, so a refusal is never asked again. */
    fun isOutgoingCallsPermissionAsked() = getBoolean(Key.OUTGOING_CALLS_PERMISSION_ASKED)
    fun markOutgoingCallsPermissionAsked() = setBoolean(Key.OUTGOING_CALLS_PERMISSION_ASKED, true)

    /** Epoch millis of the last completed update check; throttles the check-on-open trigger. */
    fun getLastUpdateCheckMillis() = getLong(Key.LAST_UPDATE_CHECK_MILLIS)
    fun setLastUpdateCheckMillis(millis: Long) = setLong(Key.LAST_UPDATE_CHECK_MILLIS, millis)

    /**
     * The install consent (W3-G17 14.2): one string `bootCount,tapElapsedMs,tag`, written in ONE edit at the tap that asked for the
     * install and read and cleared by the install worker when it starts. Format and rule live in
     * [com.baba.callvault.system.updates.UpdateInstallConsent]; null = no consent.
     */
    fun getUpdateInstallConsent() = getString(Key.UPDATE_INSTALL_CONSENT)
    fun setUpdateInstallConsent(encoded: String?) = setString(Key.UPDATE_INSTALL_CONSENT, encoded)

    /** C3: an install was held back by a call; the "Update ready" notice is owed once the call ends. */
    fun isUpdateReadyPending() = getBoolean(Key.UPDATE_READY_PENDING)
    fun setUpdateReadyPending(pending: Boolean) = setBoolean(Key.UPDATE_READY_PENDING, pending)

    /** The versionCode seen on the previous launch, used to detect that an update just landed. */
    fun getLastSeenVersionCode() = getInt(Key.LAST_SEEN_VERSION_CODE)
    fun setLastSeenVersionCode(code: Int) = setInt(Key.LAST_SEEN_VERSION_CODE, code)

    /** Time of the newest user stop the notification was already posted for (0 = none). */
    fun getStopNoticeNotifiedAt() = getLong(Key.STOP_NOTICE_NOTIFIED_AT)
    fun setStopNoticeNotifiedAt(atMillis: Long) = setLong(Key.STOP_NOTICE_NOTIFIED_AT, atMillis)

    /** Time of the newest user stop whose Home card the user closed (0 = none). */
    fun getStopNoticeCardDismissedAt() = getLong(Key.STOP_NOTICE_CARD_DISMISSED_AT)
    fun setStopNoticeCardDismissedAt(atMillis: Long) = setLong(Key.STOP_NOTICE_CARD_DISMISSED_AT, atMillis)

    /** Version name to show a dismissable "updated successfully" banner for, or null when none. */
    fun getUpdateSuccessBannerVersion() = getString(Key.UPDATE_SUCCESS_BANNER_VERSION)
    fun setUpdateSuccessBannerVersion(version: String?) = setString(Key.UPDATE_SUCCESS_BANNER_VERSION, version)

    /**
     * The app version the post-update release note was last shown for, or null if never.
     *
     * A version rather than a per-feature boolean: the note now lists the last few releases together,
     * so it should return once for each new version and then stay away. The previous design needed a
     * brand-new preference for every feature introduced, which does not scale.
     */
    fun getWhatsNewSeenVersion() = getString(Key.WHATS_NEW_SEEN_VERSION)
    fun setWhatsNewSeenVersion(version: String?) = setString(Key.WHATS_NEW_SEEN_VERSION, version)

    /** Cached name of the last-read [com.baba.callvault.integrations.adb.UsbDefaultMode], or null. */
    fun getUsbDefaultMode() = getString(Key.USB_DEFAULT_MODE)
    fun setUsbDefaultMode(mode: String?) = setString(Key.USB_DEFAULT_MODE, mode)

    /**
     * TEST-ONLY: a GitHub release API URL to fetch the update from instead of `/latest`. Not exposed
     * in the UI — set via adb to verify the update flow against a pre-release before publishing. When
     * set, prerelease/draft releases are accepted (so a `-rc` tag can be the target). Null in normal use.
     */
    fun getUpdateSourceOverrideUrl() = getString(Key.UPDATE_SOURCE_OVERRIDE_URL)
    fun setUpdateSourceOverrideUrl(url: String?) = setString(Key.UPDATE_SOURCE_OVERRIDE_URL, url)

    fun isPersistentServerEnabled() = getBoolean(Key.PERSISTENT_SERVER_ENABLED, DefaultsValue.PERSISTENT_SERVER_ENABLED)

    /** Sets whether the persistent privileged recorder daemon path is enabled. */
    fun setPersistentServerEnabled(enabled: Boolean) = setBoolean(Key.PERSISTENT_SERVER_ENABLED, enabled)

    /**
     * Whether Wireless debugging should be turned OFF once the daemon's binder is connected (and only
     * re-enabled transiently to relaunch the daemon). Only meaningful when [isPersistentServerEnabled].
     * Default false = keep WD on.
     */
    fun isWdDisableWhenIdle() = getBoolean(Key.WD_DISABLE_WHEN_IDLE, DefaultsValue.WD_DISABLE_WHEN_IDLE)

    /** Sets the "turn Wireless debugging off when the daemon is connected" policy. */
    fun setWdDisableWhenIdle(enabled: Boolean) = setBoolean(Key.WD_DISABLE_WHEN_IDLE, enabled)

    /**
     * Whether to record VoIP calls (WhatsApp/Signal/Telegram/…) as well as carrier calls. EXPERIMENTAL
     * and off by default: consent law for VoIP is stricter in many jurisdictions, and an app that opts
     * out of audio capture cannot be recorded at all.
     */
    fun isVoipRecordingEnabled() = getBoolean(Key.VOIP_RECORDING_ENABLED, DefaultsValue.VOIP_RECORDING_ENABLED)
    fun setVoipRecordingEnabled(enabled: Boolean) = setBoolean(Key.VOIP_RECORDING_ENABLED, enabled)

    /** "Record Wi-Fi calls with both sides" (G02-D3, D3-1): on by default; off keeps the policy disarmed for carrier calls and a lost far side is declared. */
    fun isWifiBothSidesEnabled() = getBoolean(Key.WIFI_BOTH_SIDES, DefaultsValue.WIFI_BOTH_SIDES)
    fun setWifiBothSidesEnabled(enabled: Boolean) = setBoolean(Key.WIFI_BOTH_SIDES, enabled)

    /**
     * Whether a detected app call starts recording by itself (true, the long-standing behaviour) or
     * only offers a Record button (false — "Ask me").
     *
     * Meaningless unless [isVoipRecordingEnabled] is on: with VoIP recording off nothing watches for
     * app calls at all, so there is nothing to ask about.
     */
    fun isVoipAutoStartEnabled() = getBoolean(Key.VOIP_AUTO_START, DefaultsValue.VOIP_AUTO_START)
    fun setVoipAutoStartEnabled(enabled: Boolean) = setBoolean(Key.VOIP_AUTO_START, enabled)

    /**
     * Whether "Resilient recording" (the audio-capture handoff, Option B) is enabled. Default false =
     * the recording path is byte-identical to daemon mode. When true and the source is handoff-compatible,
     * the app holds the live capture and a recording survives the daemon dying mid-call.
     */
    fun isHandoffPersistEnabled() = getBoolean(Key.HANDOFF_PERSIST_ENABLED, DefaultsValue.HANDOFF_PERSIST_ENABLED)

    /** Sets whether the resilient-recording (audio-handoff) path is enabled. */
    fun setHandoffPersistEnabled(enabled: Boolean) = setBoolean(Key.HANDOFF_PERSIST_ENABLED, enabled)

    // -------- Storage & General --------

    /** Gets the user-selected folder URI for storing recordings. */
    fun getRecordingFolderUri(): Uri? = getString(Key.RECORDING_FOLDER_URI, DefaultsValue.RECORDING_FOLDER_URI)?.toUri()

    /** Sets the user-selected folder URI for storing recordings. */
    fun setRecordingFolderUri(uri: Uri?) = setString(Key.RECORDING_FOLDER_URI, uri?.toString())

    /** Gets the storage routing target (Local / Drive / Both). */
    fun getStorageTarget(): StorageTarget = StorageTarget.fromKey(getString(Key.STORAGE_TARGET, DefaultsValue.STORAGE_TARGET) ?: DefaultsValue.STORAGE_TARGET)

    /**
     * Sets the storage routing target. A changed target drops the "other audio" Drive-only confirmation (G16 §4.2, M9b): a later
     * switch to Drive-only asks again before any foreign file leaves the phone.
     */
    fun setStorageTarget(target: StorageTarget) {
        if (getStorageTarget() != target) prefs.edit { remove(Key.BACKUP_OTHER_AUDIO_DRIVE_CONFIRMED.id) }
        setString(Key.STORAGE_TARGET, target.key)
    }

    /** "Back up to Drive only on unmetered Wi-Fi" (G16 §4.1, #371). Callers re-queue through DriveCopyRequeue after a change. */
    fun isDriveWifiOnly(): Boolean = getBoolean(Key.DRIVE_WIFI_ONLY, DefaultsValue.DRIVE_WIFI_ONLY)

    fun setDriveWifiOnly(enabled: Boolean) = setBoolean(Key.DRIVE_WIFI_ONLY, enabled)

    /** When a Drive job last started under the Wi-Fi-only rule: WorkManager starts one only once UNMETERED holds, so a start proves it. */
    fun getUnmeteredSeenAt(): Long = getLong(Key.UNMETERED_SEEN_AT, 0L)

    fun setUnmeteredSeenAt(at: Long) = setLong(Key.UNMETERED_SEEN_AT, at)

    /** "Also back up other audio in this folder" (G16 §4.2). Turning it off also drops its Drive-only confirmation. */
    fun isBackupOtherAudioEnabled(): Boolean = getBoolean(Key.BACKUP_OTHER_AUDIO, DefaultsValue.BACKUP_OTHER_AUDIO)

    fun setBackupOtherAudioEnabled(enabled: Boolean) {
        if (!enabled) prefs.edit { remove(Key.BACKUP_OTHER_AUDIO_DRIVE_CONFIRMED.id) }
        setBoolean(Key.BACKUP_OTHER_AUDIO, enabled)
    }

    /**
     * Whether the user confirmed that foreign files may be uploaded AND removed from this phone (checklist 9): true only while the
     * stored confirmation was given for the current setup, Drive-only with these two folders. Any change of the three reads false.
     */
    fun isBackupOtherAudioDriveConfirmed(): Boolean =
        getStorageTarget() == StorageTarget.DRIVE && getString(Key.BACKUP_OTHER_AUDIO_DRIVE_CONFIRMED) == otherAudioPin()

    fun setBackupOtherAudioDriveConfirmed(confirmed: Boolean) =
        if (confirmed) setString(Key.BACKUP_OTHER_AUDIO_DRIVE_CONFIRMED, otherAudioPin())
        else prefs.edit { remove(Key.BACKUP_OTHER_AUDIO_DRIVE_CONFIRMED.id) }

    private fun otherAudioPin(): String = "${getStorageTarget().key}|${getRecordingFolderUri()}|${getDriveFolderUri()}"

    /** How many files CallVault did not write the last backup run met (0 before any), and when. */
    fun getForeignAudioCount(): Int = getInt(Key.FOREIGN_AUDIO_COUNT, 0)

    fun getForeignAudioCountAt(): Long = getLong(Key.FOREIGN_AUDIO_COUNT_AT, 0L)

    fun setForeignAudioCount(count: Int, at: Long) = prefs.edit { putInt(Key.FOREIGN_AUDIO_COUNT.id, count); putLong(Key.FOREIGN_AUDIO_COUNT_AT.id, at) }

    /** Gets the user-selected Google Drive SAF folder URI for routing copies. */
    fun getDriveFolderUri(): Uri? = getString(Key.DRIVE_FOLDER_URI, DefaultsValue.DRIVE_FOLDER_URI)?.toUri()

    /** Sets the user-selected Google Drive SAF folder URI for routing copies. */
    fun setDriveFolderUri(uri: Uri?) = setString(Key.DRIVE_FOLDER_URI, uri?.toString())

    // -------- Transcription --------

    /** Gets when calls are transcribed (Manual / Automatic). */
    fun getTranscriptionMode(): TranscriptionMode =
        TranscriptionMode.fromKey(getString(Key.TRANSCRIPTION_MODE, DefaultsValue.TRANSCRIPTION_MODE))

    /** Sets when calls are transcribed. */
    fun setTranscriptionMode(mode: TranscriptionMode) = setString(Key.TRANSCRIPTION_MODE, mode.key)

    /** After each call: all SIMs, or one SIM (by subscription id or card id). "all" is the default (issue #81). */
    fun getTranscriptionAutoSim(): SimChoice =
        readSimChoice(Key.TRANSCRIPTION_AFTER_CALL_SIM, DefaultsValue.TRANSCRIPTION_AFTER_CALL_SIM)

    fun setTranscriptionAutoSim(choice: SimChoice) =
        setString(Key.TRANSCRIPTION_AFTER_CALL_SIM, choice.key)

    /** Reads a SIM choice. A stored "none" is rewritten to all, which is what that option became. */
    private fun readSimChoice(key: Key, default: String?): SimChoice {
        val raw = getString(key, default)
        val choice = SimChoice.fromKey(raw)
        if (raw == "none") setString(key, choice.key)
        return choice
    }

    /** Gets the hour (0-23, device local time) of the automatic transcription run. */
    fun getTranscriptionHour() = getInt(Key.TRANSCRIPTION_HOUR, DefaultsValue.TRANSCRIPTION_HOUR)

    /** Sets the hour (0-23) of the automatic transcription run. */
    fun setTranscriptionHour(hour: Int) = setInt(Key.TRANSCRIPTION_HOUR, hour)

    /** Gets the minute (0-59) of the automatic transcription run. */
    fun getTranscriptionMinute() = getInt(Key.TRANSCRIPTION_MINUTE, DefaultsValue.TRANSCRIPTION_MINUTE)

    /** Sets the minute (0-59) of the automatic transcription run. */
    fun setTranscriptionMinute(minute: Int) = setInt(Key.TRANSCRIPTION_MINUTE, minute)

    /** Whether the automatic run waits for the phone to be charging. On by default. */
    fun getTranscriptionRequiresCharging() =
        getBoolean(Key.TRANSCRIPTION_REQUIRES_CHARGING, DefaultsValue.TRANSCRIPTION_REQUIRES_CHARGING)

    /** Sets whether the automatic run waits for the phone to be charging. */
    fun setTranscriptionRequiresCharging(required: Boolean) =
        setBoolean(Key.TRANSCRIPTION_REQUIRES_CHARGING, required)

    /** How many recordings one automatic run takes on; 0 means no limit. */
    fun getTranscriptionBatchLimit() =
        getInt(Key.TRANSCRIPTION_BATCH_LIMIT, DefaultsValue.TRANSCRIPTION_BATCH_LIMIT)

    /** Sets how many recordings one automatic run takes on; 0 means no limit. */
    fun setTranscriptionBatchLimit(limit: Int) = setInt(Key.TRANSCRIPTION_BATCH_LIMIT, limit)

    /** Whether tapping Transcribe asks first, showing how long it will take. On by default. */
    fun getTranscriptionConfirmBeforeRun() =
        getBoolean(Key.TRANSCRIPTION_CONFIRM_BEFORE_RUN, DefaultsValue.TRANSCRIPTION_CONFIRM_BEFORE_RUN)

    /** Sets whether tapping Transcribe asks first. Reachable from Settings, so it can be undone. */
    fun setTranscriptionConfirmBeforeRun(confirm: Boolean) =
        setBoolean(Key.TRANSCRIPTION_CONFIRM_BEFORE_RUN, confirm)

    /**
     * Whether the summariser's requirements are shown before the download starts. On by default.
     *
     * The dialog can turn itself off, so this has to be reachable from Settings as well — a dialog
     * that can permanently remove itself with no way back is a trap, which is the same reason
     * [getTranscriptionConfirmBeforeRun] lives beside its switch.
     */
    fun getSummaryConfirmRequirements() =
        getBoolean(Key.SUMMARY_CONFIRM_REQUIREMENTS, DefaultsValue.SUMMARY_CONFIRM_REQUIREMENTS)

    fun setSummaryConfirmRequirements(confirm: Boolean) =
        setBoolean(Key.SUMMARY_CONFIRM_REQUIREMENTS, confirm)

    /**
     * The language summaries are written in, or null to work it out per recording.
     *
     * Separate from the transcription language on purpose. Whisper's setting says what language to
     * *listen* for; this says what language to *write*, and a user who transcribes with auto-detect
     * still wants their summaries in one predictable language. Null does not mean "let the model
     * decide" — see [com.baba.callvault.summary.SummaryLanguage], which always resolves it to a
     * concrete language before the prompt is built.
     */
    fun getSummaryLanguage(): String? = getString(Key.SUMMARY_LANGUAGE, null)

    fun setSummaryLanguage(language: String?) = setString(Key.SUMMARY_LANGUAGE, language)

    /**
     * This phone's measured real-time factor for [modelId], or null before it has ever run.
     *
     * Keyed by model because they differ by roughly 3x, and stored per device because the published
     * figures were measured on one phone. Held as a string: SharedPreferences has no double, and a
     * float would round a figure used to multiply hour-long recordings.
     */
    fun getTranscriptionRtf(modelId: String): Double? =
        prefs.getString(RATE_PREFIX + modelId, null)?.toDoubleOrNull()

    /** Records this phone's measured real-time factor for [modelId]. */
    fun setTranscriptionRtf(modelId: String, rtf: Double) =
        prefs.edit { putString(RATE_PREFIX + modelId, rtf.toString()) }

    /**
     * This phone's measured fixed cost per run for [modelId], or null before it has ever run.
     *
     * Separate from the rate because it behaves differently: loading an 874 MB model costs the same
     * whether the call is ten seconds or ten minutes. Folding it into the rate is what made short
     * clips measure as an impossibly slow phone in issue #26.
     */
    fun getTranscriptionLoadMs(modelId: String): Long? =
        prefs.getString(LOAD_PREFIX + modelId, null)?.toLongOrNull()

    /** Records this phone's measured fixed cost per run for [modelId]. */
    fun setTranscriptionLoadMs(modelId: String, loadMs: Long) =
        prefs.edit { putString(LOAD_PREFIX + modelId, loadMs.toString()) }

    /** Whether this phone has ever timed a real run of [modelId], as opposed to inheriting a seed. */
    fun hasMeasuredRun(modelId: String): Boolean = getTranscriptionRtf(modelId) != null

    /**
     * What a run of [model] costs on this phone: measured where it has been measured, seeded from
     * the model's published figures where it has not.
     *
     * One accessor rather than two lookups at each call site. The confirmation dialog and the
     * progress pill both need this, they must agree — a dialog promising two minutes over a bar
     * pacing itself to five is worse than either alone — and the previous shape had each of them
     * assembling it themselves from the same two preferences.
     */
    fun getRunCost(model: TranscriptionModel): TranscriptionEstimate.RunCost =
        TranscriptionEstimate.RunCost(
            loadMs = getTranscriptionLoadMs(model.id) ?: model.seedLoadMs,
            rtf = getTranscriptionRtf(model.id) ?: model.realTimeFactor,
        )

    /**
     * The thread policy the stored speeds were measured under.
     *
     * A measured factor only describes the machine that produced it, and the number of threads
     * whisper runs on is part of that machine. When the policy changes, every stored speed becomes a
     * confident description of a configuration that no longer exists — so it is discarded rather than
     * slowly averaged away over the next several runs, each of which would quote a wrong estimate.
     */
    fun getRtfCalibrationThreads(): Int = prefs.getInt(RTF_CALIBRATION_KEY, 0)

    /** Records the policy and forgets speeds measured under a different one. */
    fun setRtfCalibrationThreads(threads: Int) {
        if (getRtfCalibrationThreads() == threads) return
        prefs.edit {
            prefs.all.keys
                .filter { key ->
                    // LEGACY_RATE_PREFIX is swept too. Values under it were measured against raw
                    // audio length including the model load, which is a different quantity from what
                    // is stored now, so they must never be read back as if they meant the same thing.
                    (key.startsWith(RATE_PREFIX) || key.startsWith(LOAD_PREFIX) ||
                        key.startsWith(LEGACY_RATE_PREFIX)) && key != RTF_CALIBRATION_KEY
                }
                .forEach { remove(it) }
            putInt(RTF_CALIBRATION_KEY, threads)
        }
    }

    /** Gets the chosen model tier. */
    fun getTranscriptionModelId(): String =
        getString(Key.TRANSCRIPTION_MODEL_ID, DefaultsValue.TRANSCRIPTION_MODEL_ID)
            ?: DefaultsValue.TRANSCRIPTION_MODEL_ID

    /** Sets the chosen model tier. */
    fun setTranscriptionModelId(id: String) = setString(Key.TRANSCRIPTION_MODEL_ID, id)

    /**
     * Gets the language passed to whisper, or null to auto-detect.
     *
     * Not a soft setting: a call transcribed under the wrong language comes back as fluent nonsense
     * rather than as an error, so an unanswered question here is worse than most.
     *
     * Which is why "nobody has chosen" resolves to [DefaultsValue.TRANSCRIPTION_LANGUAGE] — the phone's
     * own language — and an explicit auto-detect is stored as [TranscriptionLanguageChoice.AUTO] rather
     * than as an absent key. Writing null for auto-detect would make the two indistinguishable and the
     * default would silently override the user, exactly as it does in work input data.
     */
    fun getTranscriptionLanguage(): String? =
        when (val stored = getString(Key.TRANSCRIPTION_LANGUAGE)) {
            null -> DefaultsValue.TRANSCRIPTION_LANGUAGE
            TranscriptionLanguageChoice.AUTO -> null
            else -> stored
        }

    /** Sets the language passed to whisper, or null to auto-detect. */
    fun setTranscriptionLanguage(language: String?) =
        setString(Key.TRANSCRIPTION_LANGUAGE, TranscriptionLanguageChoice.encode(language))

    /**
     * Whether tapping Transcribe asks which language, instead of always using the setting above.
     *
     * For phones that take calls in more than one language, where a single pin is wrong about half the
     * time. The answer applies to that recording only — see
     * [com.baba.callvault.transcription.TranscriptionLanguageChoice].
     */
    fun getTranscriptionAskLanguage() =
        getBoolean(Key.TRANSCRIPTION_ASK_LANGUAGE, DefaultsValue.TRANSCRIPTION_ASK_LANGUAGE)

    /** Sets whether tapping Transcribe asks which language. */
    fun setTranscriptionAskLanguage(ask: Boolean) = setBoolean(Key.TRANSCRIPTION_ASK_LANGUAGE, ask)

    // -------- Where to transcribe (issue #48) --------

    /** On this phone, or a cloud service with the user's own key. Unknown values read as on this phone. */
    fun getTranscriptionService(): TranscriptionService =
        TranscriptionService.fromKey(getString(Key.TRANSCRIPTION_SERVICE))

    fun setTranscriptionService(service: TranscriptionService) = setString(Key.TRANSCRIPTION_SERVICE, service.key)

    /** Whether cloud transcription may upload over mobile data. Off: Wi-Fi (unmetered) only. */
    fun getTranscriptionCloudMobileData() = getBoolean(Key.TRANSCRIPTION_CLOUD_MOBILE_DATA, false)

    fun setTranscriptionCloudMobileData(allowed: Boolean) = setBoolean(Key.TRANSCRIPTION_CLOUD_MOBILE_DATA, allowed)

    /** Whether the user has agreed, in the consent dialog, to send call audio to [service]. */
    fun hasCloudConsent(service: TranscriptionService): Boolean =
        service.key in getStringSet(Key.TRANSCRIPTION_CLOUD_CONSENT)

    fun recordCloudConsent(service: TranscriptionService) =
        setStringSet(Key.TRANSCRIPTION_CLOUD_CONSENT, getStringSet(Key.TRANSCRIPTION_CLOUD_CONSENT) + service.key)

    fun getTranscriptionCustomBaseUrl(): String = getString(Key.TRANSCRIPTION_CUSTOM_BASE_URL).orEmpty()

    /** Also voids the http OKs (W3-G13 §2.5) when the new URL's host or port is not the one they were given for (r1 LOW-3). */
    fun setTranscriptionCustomBaseUrl(url: String) {
        setString(Key.TRANSCRIPTION_CUSTOM_BASE_URL, url.trim())
        val consented = getCustomHttpConsentOrigin() ?: return
        if (com.baba.callvault.system.net.CleartextConsent.originOf(url) != consented) {
            prefs.edit { remove(Key.TRANSCRIPTION_CUSTOM_HTTP_CONSENT_HOST.id).remove(Key.TRANSCRIPTION_CUSTOM_HTTP_CONSENT_NETWORKS.id) }
        }
    }

    /** The origin (`host:port`) the stored http OKs are for, or null when there are none. An OK stored by host alone never matches. */
    fun getCustomHttpConsentOrigin(): String? = getString(Key.TRANSCRIPTION_CUSTOM_HTTP_CONSENT_HOST)?.takeIf { it.isNotBlank() }

    /**
     * The networks (salted keys) the http OK holds on, each with whether the host resolved PRIVATE when it was given (security
     * r1 MEDIUM-1). Stored as `P|<key>` (private then) or `A|<key>` (any address); an entry in neither form reads as private,
     * the narrower OK.
     */
    fun getCustomHttpConsentNetworks(): Map<String, Boolean> = getStringSet(Key.TRANSCRIPTION_CUSTOM_HTTP_CONSENT_NETWORKS)
        .associate { entry ->
            when {
                entry.startsWith(HTTP_OK_ANY) -> entry.removePrefix(HTTP_OK_ANY) to false
                entry.startsWith(HTTP_OK_PRIVATE) -> entry.removePrefix(HTTP_OK_PRIVATE) to true
                else -> entry to true
            }
        }

    /**
     * Stores the user's OK for [origin] (`host:port`) on [networkKey], given while the host was [wasPrivate]. A different origin
     * replaces the earlier OKs; a second OK on the same network replaces that network's. At most [MAX_HTTP_CONSENT_NETWORKS] networks are
     * kept (a per-connection `wifi-h:` key would otherwise grow without end); past that the set starts again with this one,
     * which only means asking again elsewhere.
     */
    fun grantCustomHttpConsent(origin: String, networkKey: String, wasPrivate: Boolean) {
        val sameHost = getCustomHttpConsentOrigin() == origin
        val before = if (sameHost) getCustomHttpConsentNetworks() - networkKey else emptyMap()
        val kept = if (before.size >= MAX_HTTP_CONSENT_NETWORKS) emptyMap() else before
        val after = (kept + (networkKey to wasPrivate)).map { (key, private) -> (if (private) HTTP_OK_PRIVATE else HTTP_OK_ANY) + key }.toSet()
        prefs.edit {
            putString(Key.TRANSCRIPTION_CUSTOM_HTTP_CONSENT_HOST.id, origin)
            putStringSet(Key.TRANSCRIPTION_CUSTOM_HTTP_CONSENT_NETWORKS.id, after)
        }
    }

    fun getTranscriptionCustomModel(): String = getString(Key.TRANSCRIPTION_CUSTOM_MODEL).orEmpty()

    fun setTranscriptionCustomModel(model: String) = setString(Key.TRANSCRIPTION_CUSTOM_MODEL, model.trim())

    /** The endpoint for the chosen service, or null when on this phone or Custom is incomplete. */
    fun getCloudEndpoint(service: TranscriptionService = getTranscriptionService()): CloudEndpoint? =
        CloudEndpoint.resolve(service, getTranscriptionCustomBaseUrl(), getTranscriptionCustomModel())

    // -------- Where privileges come from --------

    /**
     * Whether the recorder is started by CallVault's own embedded ADB or by a Shizuku server.
     *
     * Never null and never unknown: an unrecognised stored value answers
     * [PrivilegedMode.STANDALONE], so a downgrade cannot leave the app in a mode it cannot serve.
     */
    fun getPrivilegedMode(): PrivilegedMode =
        PrivilegedMode.fromKey(getString(Key.PRIVILEGED_MODE, DefaultsValue.PRIVILEGED_MODE))

    /** Sets where privileges come from. Changing this tears down one backend and starts the other. */
    fun setPrivilegedMode(mode: PrivilegedMode) = setString(Key.PRIVILEGED_MODE, mode.key)

    /** The versionCode of the last Shizuku host a binder was accepted from; 0 when none was (first run on a build that records it). */
    fun getShizukuHostVersion(): Int = getInt(Key.SHIZUKU_HOST_VERSION, 0)

    /** Written with `apply()` on each accepted Shizuku delivery: a lost write leaves the old value, which reads as "changed". */
    fun setShizukuHostVersion(version: Int) = setInt(Key.SHIZUKU_HOST_VERSION, version)

    /**
     * Turns off every opt-in [mode] cannot honour, and reports what was turned off.
     *
     * Called when the mode changes. Leaving them on would be worse than cosmetic: each of these reads as
     * a promise on the settings screen, and two of them (resilient recording, VoIP) previously produced
     * **silent empty recordings** rather than an error when the mode could not deliver.
     *
     * Only ever switches things OFF, and only things the mode cannot do — so returning to standalone
     * cannot silently re-enable something the user had deliberately turned off. They stay off until the
     * user asks for them again, which is the safe direction to be wrong in.
     */
    fun disableWhatModeCannotDo(
        mode: PrivilegedMode,
        sdk: Int = android.os.Build.VERSION.SDK_INT,
    ): Set<ModeCapability> {
        val turnedOff = mutableSetOf<ModeCapability>()
        val marks = getStringSet(Key.MODE_AUTO_DISABLED).toMutableSet()

        gatedSwitches().forEach { gated ->
            // The Android version counts too (backlog #1): a switch this phone can never honour — app calls
            // below Android 14 — is off, exactly like one the mode cannot honour.
            if (gated.capability.isAvailable(mode, sdk) || !gated.isOn()) return@forEach
            gated.set(false)
            // Remember that WE turned this one off, so [restoreWhatModeCanDoAgain] can undo exactly
            // this and nothing else. Recorded per switch rather than per capability: VoIP recording and
            // VoIP auto-start share a capability, and restoring them together would hand auto-start to
            // someone who only ever wanted the prompt.
            marks += gated.id
            turnedOff += gated.capability
        }

        if (turnedOff.isNotEmpty()) setStringSet(Key.MODE_AUTO_DISABLED, marks)
        return turnedOff
    }

    /**
     * Turns back on what *this app* turned off, once [mode] can honour it again, and reports what came
     * back.
     *
     * The counterpart to [disableWhatModeCannotDo], and the reason a mode round trip is no longer a
     * one-way door. Trying Shizuku once and coming straight back used to leave resilient recording,
     * VoIP recording and offline recording off for good, with nothing on screen saying so — recording
     * still worked, so there was no symptom, and the user simply lost the setup they had chosen.
     *
     * **Only ever restores switches recorded by [disableWhatModeCannotDo]**, which by construction were
     * on immediately before it turned them off. So the safety property that made this one-way in the
     * first place still holds exactly: a switch the *user* turned off is never touched, because it was
     * never recorded. A restored switch's record is consumed, so a later reconcile cannot resurrect
     * something the user turned off in the meantime.
     */
    fun restoreWhatModeCanDoAgain(
        mode: PrivilegedMode,
        sdk: Int = android.os.Build.VERSION.SDK_INT,
    ): Set<ModeCapability> {
        val marks = getStringSet(Key.MODE_AUTO_DISABLED)
        if (marks.isEmpty()) return emptySet()

        val restored = mutableSetOf<ModeCapability>()
        val remaining = marks.toMutableSet()

        gatedSwitches().forEach { gated ->
            // Still impossible in this mode? Keep the record rather than dropping it — an app start in
            // Shizuku mode must be a no-op, not an amnesia.
            // Both gates: the one that turned it off, and the one a restore needs ([GatedSwitch.restoreGate]).
            if (gated.id !in marks || !gated.capability.isAvailable(mode, sdk) || !gated.restoreGate.isAvailable(mode, sdk)) return@forEach
            gated.set(true)
            remaining -= gated.id
            restored += gated.capability
        }

        if (restored.isNotEmpty()) setStringSet(Key.MODE_AUTO_DISABLED, remaining)
        return restored
    }

    /**
     * One user-facing switch a privileged mode can make impossible, and how to read and write it.
     *
     * The single table both [disableWhatModeCannotDo] and [restoreWhatModeCanDoAgain] walk, so the two
     * directions cannot drift apart — a switch added to one is automatically handled by the other.
     */
    private class GatedSwitch(
        /** Stable across preference renames: it is persisted, so it must never change. */
        val id: String,
        val capability: ModeCapability,
        val isOn: () -> Boolean,
        val set: (Boolean) -> Unit,
        /**
         * What a restore also needs. The same as [capability] unless a mark can come from an older version whose gate was
         * narrower: 2.5.1 gated the Wi-Fi auto-approve switch on Wireless debugging control, and a mark it wrote must be
         * restored only where that holds (N2-077). Nothing writes this mark in 2.5.2 (the capability is available everywhere).
         */
        val restoreGate: ModeCapability = capability,
    )

    /** Each mode-gated switch's restore gate — read by ModeRestoreGateTest. */
    internal fun restoreGateCapabilities(): Map<String, ModeCapability> =
        gatedSwitches().associate { it.id to it.restoreGate }

    /** Whether [id] is marked as turned off by a mode switch (and so is restored by [restoreWhatModeCanDoAgain]). */
    fun isModeMarked(id: String): Boolean = id in getStringSet(Key.MODE_AUTO_DISABLED)

    /**
     * Forgets the mark of [id], on the user's own tap on that switch: the user has now decided, so nothing may restore it later.
     * Leaves every other mark. Writes nothing when there is no such mark, and never writes over an unreadable mark set.
     */
    fun forgetModeMark(id: String) {
        val marks = getStringSet(Key.MODE_AUTO_DISABLED)
        if (id !in marks) return
        setStringSet(Key.MODE_AUTO_DISABLED, marks - id)
    }

    /** Each mode-gated switch's id and the capability that gates it — read by SettingDecisionsTest. */
    internal fun gatedSwitchCapabilities(): Map<String, ModeCapability> =
        gatedSwitches().associate { it.id to it.capability }

    private fun gatedSwitches(): List<GatedSwitch> = listOf(
        GatedSwitch(
            "handoff_persist", ModeCapability.RESILIENT_RECORDING,
            ::isHandoffPersistEnabled, ::setHandoffPersistEnabled,
        ),
        GatedSwitch(
            "voip_recording", ModeCapability.VOIP_RECORDING,
            ::isVoipRecordingEnabled, ::setVoipRecordingEnabled,
        ),
        GatedSwitch(
            "voip_auto_start", ModeCapability.VOIP_RECORDING,
            ::isVoipAutoStartEnabled, ::setVoipAutoStartEnabled,
        ),
        GatedSwitch(
            "offline_recording", ModeCapability.OFFLINE_RECORDING,
            ::isOfflineRecordingEnabled, ::setOfflineRecordingEnabled,
        ),
        GatedSwitch(
            "persistent_server", ModeCapability.DAEMON_KEEP_ALIVE,
            ::isPersistentServerEnabled, ::setPersistentServerEnabled,
        ),
        GatedSwitch(
            "wd_disable_when_idle", ModeCapability.WIRELESS_DEBUGGING_CONTROL,
            ::isWdDisableWhenIdle, ::setWdDisableWhenIdle,
        ),
        GatedSwitch(
            "wd_auto_approve_network", ModeCapability.WIFI_NETWORK_APPROVAL,
            ::isWifiNetworkAutoApproveEnabled, ::setWifiNetworkAutoApproveEnabled,
            restoreGate = ModeCapability.WIRELESS_DEBUGGING_CONTROL,
        ),
        GatedSwitch(
            "wd_never_turn_off", ModeCapability.WIRELESS_DEBUGGING_CONTROL,
            ::isWirelessDebuggingNeverTurnOff, ::setWirelessDebuggingNeverTurnOff,
        ),
        GatedSwitch(
            "wd_during_calls", ModeCapability.WIRELESS_DEBUGGING_CONTROL,
            ::isWirelessDebuggingDuringCalls, ::setWirelessDebuggingDuringCalls,
        ),
    )

    /**
     * Whether the privileged transport this mode uses has been set up.
     *
     * **Not the same question as "is it paired".** Pairing is standalone's answer; a Shizuku user never
     * pairs anything and would otherwise read as permanently unfinished — which is exactly what kept the
     * boot receiver, the app-start warmup and onboarding from ever running in Shizuku mode.
     *
     * Deliberately a *persisted* fact rather than a live check, matching what `isAdbPaired` was used for:
     * a live connection is per-process and would force re-onboarding on every launch.
     */
    fun isPrivilegedTransportSetUp(): Boolean = when (getPrivilegedMode()) {
        PrivilegedMode.STANDALONE -> isAdbPaired()
        // The user chose Shizuku explicitly; whether its server happens to be running right now is a
        // liveness question, answered separately by SetupPrerequisites and the status card.
        PrivilegedMode.SHIZUKU -> true
    }

    // -------- Who is who on a transcript --------

    /**
     * The user's own answer to which channel is the far party, as a `ChannelMap` key.
     *
     * Outranks everything the app works out for itself. Null means nothing has been said, and the
     * guess stands.
     */
    fun getSpeakerMapOverride(): String? = getString(Key.SPEAKER_MAP_OVERRIDE, null)

    fun setSpeakerMapOverride(key: String?) = setString(Key.SPEAKER_MAP_OVERRIDE, key)

    /**
     * The same answer for app calls (G10 §6.4, #320): a Swap acts on the family of the transcript on screen, so correcting
     * an app call never moves the carrier map, nor the other way round. Since 2.5.2 [getSpeakerMapOverride] is the carrier
     * family's. Null means nothing has been said, and app calls stay "you on channel A".
     */
    fun getSpeakerMapOverrideApp(): String? = getString(Key.SPEAKER_MAP_OVERRIDE_APP, null)

    fun setSpeakerMapOverrideApp(key: String?) = setString(Key.SPEAKER_MAP_OVERRIDE_APP, key)

    /**
     * Whether the user has ever answered the "is this right?" offer.
     *
     * Confirming and correcting both count: either way they have looked, and the transcript stops
     * asking. Kept apart from the override so that agreeing with the guess is also an answer.
     */
    fun getSpeakerMapConfirmed(): Boolean = getBoolean(Key.SPEAKER_MAP_CONFIRMED, false)

    fun setSpeakerMapConfirmed(confirmed: Boolean) = setBoolean(Key.SPEAKER_MAP_CONFIRMED, confirmed)

    /** Per call family (#320): [app] reads the app-call family's answer, else the carrier family's (the old key). */
    fun getSpeakerMapConfirmed(app: Boolean): Boolean =
        if (app) getBoolean(Key.SPEAKER_MAP_CONFIRMED_APP, false) else getSpeakerMapConfirmed()

    fun setSpeakerMapConfirmed(confirmed: Boolean, app: Boolean) =
        if (app) setBoolean(Key.SPEAKER_MAP_CONFIRMED_APP, confirmed) else setSpeakerMapConfirmed(confirmed)

    // -------- App lock --------

    /**
     * Whether opening the app requires the device unlock.
     *
     * Off by default. On is the safer setting, but a lock nobody asked for on an app somebody already
     * relies on reads as a malfunction the first time it appears — and
     * [com.baba.callvault.system.AppLock.isEnabled] gates this on the phone actually having a screen
     * lock, so a stored `true` is a request rather than a guarantee.
     */
    fun isAppLockEnabled(): Boolean = getBoolean(Key.APP_LOCK_ENABLED, false)

    fun setAppLockEnabled(enabled: Boolean) = setBoolean(Key.APP_LOCK_ENABLED, enabled)

    /**
     * Whether to allow screenshots (and the Recents thumbnail) while the app lock is on.
     *
     * Default false: with the lock on, [com.baba.callvault.MainActivity.applySecureFlag] sets
     * `FLAG_SECURE`, which Android uses for both the screenshot block and the Recents blur — there is no
     * way to keep one without the other. Turning this on clears the flag so the owner can screenshot
     * their own app, at the cost of the Recents thumbnail no longer being hidden. Meaningless when the
     * lock is off (the flag is never set then), so the UI only exposes it alongside the lock.
     */
    fun isAllowScreenshots(): Boolean = getBoolean(Key.ALLOW_SCREENSHOTS, false)

    fun setAllowScreenshots(allow: Boolean) = setBoolean(Key.ALLOW_SCREENSHOTS, allow)

    // -------- Sync Schedule --------

    /** Gets the cloud sync cadence (Immediate / Daily / Weekly). */
    fun getSyncScheduleMode(): SyncScheduleMode = SyncScheduleMode.fromKey(getString(Key.SYNC_SCHEDULE_MODE, DefaultsValue.SYNC_SCHEDULE_MODE))

    /** Sets the cloud sync cadence. */
    fun setSyncScheduleMode(mode: SyncScheduleMode) = setString(Key.SYNC_SCHEDULE_MODE, mode.key)

    /** The master recording On/Off switch (ACTIVE / STOPPED). Survives a reboot. */
    fun getRecordingState(): RecordingState = RecordingState.fromKey(getString(Key.RECORDING_STATE, DefaultsValue.RECORDING_STATE))

    /** Sets the master recording switch. */
    fun setRecordingState(state: RecordingState) {
        setString(Key.RECORDING_STATE, state.key)
        // N2-019 (G04-E): the locked-boot notice's one flag follows the switch (device-protected, written asynchronously).
        com.baba.callvault.services.boot.LockedBootMirror.write(appContext, this)
    }

    /** Gets the scheduled sweep hour (0-23) for Daily/Weekly modes. */
    fun getSyncTimeHour() = getInt(Key.SYNC_TIME_HOUR, DefaultsValue.SYNC_TIME_HOUR)

    /** Sets the scheduled sweep hour (0-23). */
    fun setSyncTimeHour(hour: Int) = setInt(Key.SYNC_TIME_HOUR, hour)

    /** Gets the scheduled sweep minute (0-59) for Daily/Weekly modes. */
    fun getSyncTimeMinute() = getInt(Key.SYNC_TIME_MINUTE, DefaultsValue.SYNC_TIME_MINUTE)

    /** Sets the scheduled sweep minute (0-59). */
    fun setSyncTimeMinute(minute: Int) = setInt(Key.SYNC_TIME_MINUTE, minute)

    /** Gets the scheduled sweep day-of-week for Weekly mode (java.util.Calendar: SUNDAY=1..SATURDAY=7). */
    fun getSyncDayOfWeek() = getInt(Key.SYNC_DAY_OF_WEEK, DefaultsValue.SYNC_DAY_OF_WEEK)

    /** Sets the scheduled sweep day-of-week (java.util.Calendar: SUNDAY=1..SATURDAY=7). */
    fun setSyncDayOfWeek(day: Int) = setInt(Key.SYNC_DAY_OF_WEEK, day)

    // --- Retention (auto-delete old recordings; 0 = keep forever) ---

    /** Whether device & Drive share one retention period (true) or each has its own (false). */
    fun isRetentionLinked() = getBoolean(Key.RETENTION_LINKED, DefaultsValue.RETENTION_LINKED)

    /** Sets whether device & Drive share one retention period. */
    fun setRetentionLinked(linked: Boolean) = setBoolean(Key.RETENTION_LINKED, linked)

    /**
     * Apps whose calls must NOT be recorded.
     *
     * Exclusions, not an allow-list, and the direction matters: an allow-list stored literally
     * starts out empty, and an empty allow-list means "record nothing" — every existing user would
     * silently stop recording app calls on upgrade. Empty here means "record everything", which is
     * both the safe default and the behaviour before the setting existed.
     */
    fun getVoipExcludedPackages() = getStringSet(Key.VOIP_EXCLUDED_PACKAGES)

    /** G03-C: the packages the user marked "Treat as a calling app" (they may start a normal-mode recording or prompt). */
    fun getVoipUserCallApps() = getStringSet(Key.VOIP_USER_CALL_APPS)
    fun setVoipUserCallApps(packages: Set<String>) = setStringSet(Key.VOIP_USER_CALL_APPS, packages)

    /** Whether the ignored-contacts lists also apply to app calls, by the caller's name or number (#51). */
    fun isVoipApplyIgnoredContactsEnabled() =
        getBoolean(Key.VOIP_APPLY_IGNORED_CONTACTS, DefaultsValue.VOIP_APPLY_IGNORED_CONTACTS)

    fun setVoipApplyIgnoredContactsEnabled(enabled: Boolean) { writeFilter(Key.VOIP_APPLY_IGNORED_CONTACTS.id, enabled) }

    /** Replaces the set of apps whose calls are not recorded. */
    fun setVoipExcludedPackages(packages: Set<String>) { writeFilter(Key.VOIP_EXCLUDED_PACKAGES.id, packages) }

    /** Whether the recordings folder carries a `.nomedia` file, hiding it from media apps. */
    fun isHideRecordingsEnabled() = getBoolean(Key.HIDE_RECORDINGS, DefaultsValue.HIDE_RECORDINGS)

    fun setHideRecordingsEnabled(enabled: Boolean) = setBoolean(Key.HIDE_RECORDINGS, enabled)

    /** Whether the folder's `.nomedia` file is CallVault's — only then may turning the setting off remove it. */
    fun isNomediaCreatedByUs() = getBoolean(Key.NOMEDIA_CREATED_BY_US, false)

    fun setNomediaCreatedByUs(created: Boolean) = setBoolean(Key.NOMEDIA_CREATED_BY_US, created)

    /** Whether to write a BCR-compatible `.json` details file beside each recording. */
    fun isWriteMetadataFileEnabled() = getBoolean(Key.WRITE_METADATA_FILE, DefaultsValue.WRITE_METADATA_FILE)

    /** Sets whether a `.json` details file is written beside each recording. */
    fun setWriteMetadataFileEnabled(enabled: Boolean) = setBoolean(Key.WRITE_METADATA_FILE, enabled)

    /** Whether each phone call shows which SIM it used (opt-in, for dual-SIM phones). */
    fun isShowSimLabelEnabled() = getBoolean(Key.SHOW_SIM_LABEL, DefaultsValue.SHOW_SIM_LABEL)

    /** Sets whether each phone call shows which SIM it used. */
    fun setShowSimLabelEnabled(enabled: Boolean) = setBoolean(Key.SHOW_SIM_LABEL, enabled)

    /** Whether to write a `.md` transcript + notes file beside each recording (for PC backup). */
    fun isWriteTranscriptSidecarEnabled() = getBoolean(Key.WRITE_TRANSCRIPT_SIDECAR, DefaultsValue.WRITE_TRANSCRIPT_SIDECAR)

    /** Sets whether a transcript + notes sidecar is written beside each recording. */
    fun setWriteTranscriptSidecarEnabled(enabled: Boolean) = setBoolean(Key.WRITE_TRANSCRIPT_SIDECAR, enabled)

    /** Discard finished recordings shorter than this many seconds (0 = keep every recording). */
    fun getMinDurationSeconds() = getInt(Key.MIN_DURATION_SECONDS, DefaultsValue.MIN_DURATION_SECONDS)

    /** Sets the shortest recording worth keeping, in seconds (0 = keep every recording). */
    fun setMinDurationSeconds(seconds: Int) = setInt(Key.MIN_DURATION_SECONDS, seconds)

    /**
     * #539: days the trash keeps a delete; 0 = the trash is off. A stored value that is not one of
     * [com.baba.callvault.data.trash.TrashSettings.KEEP_CHOICES], or not an Int, reads as the default (30): never as Off, because
     * Off makes every delete permanent, the stricter direction. Read directly, not through [getInt], whose unreadable fallback
     * for a deleting key is 0 (right for retention, wrong here).
     */
    fun getTrashKeepDays(): Int {
        val fallback = com.baba.callvault.data.trash.TrashSettings.DEFAULT_KEEP_DAYS
        val stored = try { prefs.getInt(Key.TRASH_KEEP_DAYS.id, fallback) } catch (_: ClassCastException) { fallback }
        return stored.takeIf { it in com.baba.callvault.data.trash.TrashSettings.KEEP_CHOICES } ?: fallback
    }

    /** #539: only a [com.baba.callvault.data.trash.TrashSettings.KEEP_CHOICES] value is written. */
    fun setTrashKeepDays(days: Int) {
        require(days in com.baba.callvault.data.trash.TrashSettings.KEEP_CHOICES) { "not a keep choice" }
        setInt(Key.TRASH_KEEP_DAYS, days)
    }

    /** #539 "When I delete": an unknown or unreadable stored value reads as Ask (the dialog asks; nothing is decided for the user). */
    fun getDeleteDefault(): com.baba.callvault.data.trash.DeleteDefault =
        com.baba.callvault.data.trash.DeleteDefault.fromKey(
            try { prefs.getString(Key.DELETE_DEFAULT.id, null) } catch (_: ClassCastException) { null },
        )

    fun setDeleteDefault(value: com.baba.callvault.data.trash.DeleteDefault) = setString(Key.DELETE_DEFAULT, value.key)

    /** Delete the oldest device recordings once the library exceeds this many bytes (0 = no cap). */
    fun getStorageCapBytes() = getLong(Key.STORAGE_CAP_BYTES, DefaultsValue.STORAGE_CAP_BYTES)

    /** Sets the on-device size cap in bytes (0 = no cap). */
    fun setStorageCapBytes(bytes: Long) = setLong(Key.STORAGE_CAP_BYTES, bytes)

    /** Retention in days for on-device recordings (0 = keep forever). */
    fun getRetentionLocalDays() = getInt(Key.RETENTION_LOCAL_DAYS, DefaultsValue.RETENTION_LOCAL_DAYS)

    /** Sets the on-device retention in days (0 = keep forever). */
    fun setRetentionLocalDays(days: Int) = setInt(Key.RETENTION_LOCAL_DAYS, days)

    /** Retention in days for Drive recordings (0 = keep forever). */
    fun getRetentionDriveDays() = getInt(Key.RETENTION_DRIVE_DAYS, DefaultsValue.RETENTION_DRIVE_DAYS)

    /** Sets the Drive retention in days (0 = keep forever). */
    fun setRetentionDriveDays(days: Int) = setInt(Key.RETENTION_DRIVE_DAYS, days)

    /** Hour (0-23, local time) the daily retention sweep runs. */
    fun getRetentionTimeHour() = getInt(Key.RETENTION_TIME_HOUR, DefaultsValue.RETENTION_TIME_HOUR)

    /** Sets the retention sweep hour (0-23, local time). */
    fun setRetentionTimeHour(hour: Int) = setInt(Key.RETENTION_TIME_HOUR, hour)

    /** Minute (0-59) the daily retention sweep runs. */
    fun getRetentionTimeMinute() = getInt(Key.RETENTION_TIME_MINUTE, DefaultsValue.RETENTION_TIME_MINUTE)

    /** Sets the retention sweep minute (0-59). */
    fun setRetentionTimeMinute(minute: Int) = setInt(Key.RETENTION_TIME_MINUTE, minute)

    /** Checks if vibration is enabled for notifications/actions. */
    fun isVibrationEnabled() = getBoolean(Key.VIBRATION_ENABLED, DefaultsValue.VIBRATION_ENABLED)
    
    /** Sets whether vibration is enabled. */
    fun setVibrationEnabled(enabled: Boolean) = setBoolean(Key.VIBRATION_ENABLED, enabled)

    // -------- Automation --------

    /** Checks if auto-recording for incoming calls is enabled. */
    /**
     * Whether CallVault handles carrier calls at all.
     *
     * This is the master switch that makes "app calls only" a real mode rather than a combination
     * users have to infer. Turning the two auto-record switches off does NOT achieve it: that is the
     * "Ask me" state, and CallVault still posts a standby notification with a Record button on every
     * single phone call. With this off, a carrier call is ignored end to end — no recording, no
     * notification, nothing on the status card.
     *
     * Defaults to **on**, so no existing install changes behaviour; the quiet mode is opted into.
     */
    fun isCarrierRecordingEnabled() = getBoolean(Key.CARRIER_RECORDING_ENABLED, DefaultsValue.CARRIER_RECORDING_ENABLED)
    fun setCarrierRecordingEnabled(enabled: Boolean) = setBoolean(Key.CARRIER_RECORDING_ENABLED, enabled)

    fun isAutoRecordIncomingEnabled() = getBoolean(Key.AUTO_RECORD_INCOMING, DefaultsValue.AUTO_RECORD_INCOMING)
    
    /** Sets whether auto-recording for incoming calls is enabled. */
    fun setAutoRecordIncomingEnabled(enabled: Boolean) = setBoolean(Key.AUTO_RECORD_INCOMING, enabled)

    /** Checks if auto-recording for outgoing calls is enabled. */
    fun isAutoRecordOutgoingEnabled() = getBoolean(Key.AUTO_RECORD_OUTGOING, DefaultsValue.AUTO_RECORD_OUTGOING)
    
    /** Sets whether auto-recording for outgoing calls is enabled. */
    fun setAutoRecordOutgoingEnabled(enabled: Boolean) = setBoolean(Key.AUTO_RECORD_OUTGOING, enabled)

    /**
     * Whether an outgoing phone call is recorded from the moment it is answered rather than from the
     * dial. Phone calls only: an app call has no answer signal to wait for. See AnswerWait.
     */
    fun isRecordFromAnswerEnabled() = getBoolean(Key.RECORD_FROM_ANSWER, DefaultsValue.RECORD_FROM_ANSWER)
    fun isCallWatchEnabled() = getBoolean(Key.CALL_WATCH_ENABLED, true); fun setCallWatchEnabled(on: Boolean) = setBoolean(Key.CALL_WATCH_ENABLED, on)

    fun setRecordFromAnswerEnabled(enabled: Boolean) = setBoolean(Key.RECORD_FROM_ANSWER, enabled)

    // -------- Keep or delete after the call --------

    /** Whether a finished recording is kept outright or held for a keep-or-delete answer. */
    fun getAfterCallMode() = AfterCallMode.fromKey(getString(Key.AFTER_CALL_MODE, DefaultsValue.AFTER_CALL_MODE.key))

    fun setAfterCallMode(mode: AfterCallMode) = setString(Key.AFTER_CALL_MODE, mode.key)

    /** How the keep-or-delete question is asked. */
    fun getAfterCallAskStyle() = AfterCallAskStyle.fromKey(getString(Key.AFTER_CALL_ASK_STYLE, DefaultsValue.AFTER_CALL_ASK_STYLE.key))

    fun setAfterCallAskStyle(style: AfterCallAskStyle) = setString(Key.AFTER_CALL_ASK_STYLE, style.key)

    /** What becomes of a recording whose question is never answered. */
    fun getAfterCallUnanswered() = AfterCallUnanswered.fromKey(getString(Key.AFTER_CALL_UNANSWERED, DefaultsValue.AFTER_CALL_UNANSWERED.key))

    fun setAfterCallUnanswered(choice: AfterCallUnanswered) = setString(Key.AFTER_CALL_UNANSWERED, choice.key)

    // -------- Filters & Contacts --------

    /** Checks if recording should be ignored for incoming anonymous calls. */
    fun isIgnoreAnonymousIncomingEnabled() = getBoolean(Key.IGNORE_ANONYMOUS_INCOMING, DefaultsValue.IGNORE_ANONYMOUS_INCOMING)
    
    /** Sets whether to ignore recording for incoming anonymous calls. */
    fun setIgnoreAnonymousIncomingEnabled(enabled: Boolean) = setBoolean(Key.IGNORE_ANONYMOUS_INCOMING, enabled)

    /** Checks if recording should be ignored for incoming cross-country calls. */
    fun isIgnoreCrossCountryIncomingEnabled() = getBoolean(Key.IGNORE_CROSS_COUNTRY_INCOMING, DefaultsValue.IGNORE_CROSS_COUNTRY_INCOMING)
    
    /** Sets whether to ignore recording for incoming cross-country calls. */
    fun setIgnoreCrossCountryIncomingEnabled(enabled: Boolean) = setBoolean(Key.IGNORE_CROSS_COUNTRY_INCOMING, enabled)

    /** Checks if recording should be ignored for outgoing cross-country calls. */
    fun isIgnoreCrossCountryOutgoingEnabled() = getBoolean(Key.IGNORE_CROSS_COUNTRY_OUTGOING, DefaultsValue.IGNORE_CROSS_COUNTRY_OUTGOING)
    
    /** Sets whether to ignore recording for outgoing cross-country calls. */
    fun setIgnoreCrossCountryOutgoingEnabled(enabled: Boolean) = setBoolean(Key.IGNORE_CROSS_COUNTRY_OUTGOING, enabled)

    /** Gets the contacts mode defining which incoming calls are ignored. */
    fun getIgnoreContactsModeIncoming() = IgnoreContactsMode.fromKey(getString(Key.IGNORE_CONTACTS_MODE_INCOMING, DefaultsValue.IGNORE_CONTACTS_MODE_INCOMING.key))
    
    /** Sets the contacts mode defining which incoming calls are ignored. */
    fun setIgnoreContactsModeIncoming(mode: IgnoreContactsMode) { writeFilter(Key.IGNORE_CONTACTS_MODE_INCOMING.id, mode.key) }

    /** Gets the contacts mode defining which outgoing calls are ignored. */
    fun getIgnoreContactsModeOutgoing() = IgnoreContactsMode.fromKey(getString(Key.IGNORE_CONTACTS_MODE_OUTGOING, DefaultsValue.IGNORE_CONTACTS_MODE_OUTGOING.key))
    
    /** Sets the contacts mode defining which outgoing calls are ignored. */
    fun setIgnoreContactsModeOutgoing(mode: IgnoreContactsMode) { writeFilter(Key.IGNORE_CONTACTS_MODE_OUTGOING.id, mode.key) }

    /** Gets the set of specific contact numbers to ignore for incoming calls. */
    fun getIgnoredContactsIncoming() = getStringSet(Key.IGNORED_CONTACTS_INCOMING, DefaultsValue.IGNORED_CONTACTS_INCOMING)
    
    /** Sets the set of specific contact numbers to ignore for incoming calls. */
    fun setIgnoredContactsIncoming(numbers: Set<String>) { writeFilter(Key.IGNORED_CONTACTS_INCOMING.id, numbers) }

    /** Gets the set of specific contact numbers to ignore for outgoing calls. */
    fun getIgnoredContactsOutgoing() = getStringSet(Key.IGNORED_CONTACTS_OUTGOING, DefaultsValue.IGNORED_CONTACTS_OUTGOING)
    
    /** Sets the set of specific contact numbers to ignore for outgoing calls. */
    fun setIgnoredContactsOutgoing(numbers: Set<String>) { writeFilter(Key.IGNORED_CONTACTS_OUTGOING.id, numbers) }

    /** Numbers recorded automatically on incoming calls when the mode is [IgnoreContactsMode.ONLY_SELECTED]. */
    fun getRecordOnlyContactsIncoming() = getStringSet(Key.RECORD_ONLY_CONTACTS_INCOMING, DefaultsValue.RECORD_ONLY_CONTACTS_INCOMING)

    fun setRecordOnlyContactsIncoming(numbers: Set<String>) { writeFilter(Key.RECORD_ONLY_CONTACTS_INCOMING.id, numbers) }

    /** Numbers recorded automatically on outgoing calls when the mode is [IgnoreContactsMode.ONLY_SELECTED]. */
    fun getRecordOnlyContactsOutgoing() = getStringSet(Key.RECORD_ONLY_CONTACTS_OUTGOING, DefaultsValue.RECORD_ONLY_CONTACTS_OUTGOING)

    fun setRecordOnlyContactsOutgoing(numbers: Set<String>) { writeFilter(Key.RECORD_ONLY_CONTACTS_OUTGOING.id, numbers) }

    // -------- Debug --------

    /** Checks if logging features are enabled. */
    /**
     * The logcat ring size (KiB) as it was before debug logging grew it, or null when it was never
     * successfully read.
     *
     * Null is load-bearing: restoring a size we only guessed at would shrink a buffer the user or the
     * OEM had deliberately enlarged, so an unreadable reading leaves the ring alone instead.
     */
    fun getLogcatRingPreviousKib(): Int? =
        getInt(Key.LOGCAT_RING_PREVIOUS_KIB, -1).takeIf { it > 0 }

    fun setLogcatRingPreviousKib(kib: Int?) {
        prefs.edit {
            if (kib == null) remove(Key.LOGCAT_RING_PREVIOUS_KIB.id)
            else putInt(Key.LOGCAT_RING_PREVIOUS_KIB.id, kib)
        }
    }

    fun isLoggingEnabled() = getBoolean(Key.LOGGING_ENABLED, DefaultsValue.LOGGING_ENABLED)

    /**
     * Whether the Wireless debugging switch that is currently on was turned on by CallVault: the owner of the current ON in the
     * [com.baba.callvault.integrations.adb.WdLedger] (BabApps #434). Kept here so the many readers do not change.
     *
     * The ledger is durable because the answer has to survive the app being killed: without it, the first ADB operation
     * after a restart would treat a switch the user flipped as ours and turn it off, which is the whole of #30.
     */
    fun wasWirelessDebuggingEnabledByUs() = ledger().weOwnCurrentOn

    /** Records who turned Wireless debugging on. True: ours. False: if it was ours it is nobody's now; anyone else's ownership is left as it is. */
    fun setWirelessDebuggingEnabledByUs(byUs: Boolean) {
        val l = ledger()
        if (byUs) l.setOnOwner(com.baba.callvault.integrations.adb.WdActor.OURS)
        else l.setOnOwnerIf(com.baba.callvault.integrations.adb.WdActor.OURS, null) // one atomic step: never a check, then a write over someone else's answer
    }

    /**
     * Whether CallVault must not switch Wireless debugging on by itself: the user wants it off, or it was switched off and nothing says
     * who did it, so the user is being asked ([com.baba.callvault.integrations.adb.UserWdWish.ASKING]). Unless [isWirelessDebuggingEnforced],
     * CallVault does not switch it back on while this is true. The name is the old one; the answer comes from the ledger.
     */
    fun wasWirelessDebuggingTurnedOffByUser() = ledger().wish.let {
        it == com.baba.callvault.integrations.adb.UserWdWish.WANTS_OFF || it == com.baba.callvault.integrations.adb.UserWdWish.ASKING
    }

    /** True: the user wants it off. False: nobody is holding it off any more (a wish to have it on is left as it is). */
    fun setWirelessDebuggingTurnedOffByUser(byUser: Boolean) {
        val l = ledger()
        if (byUser) l.setWish(com.baba.callvault.integrations.adb.UserWdWish.WANTS_OFF, SafeLine.of(WdLines.WHY_USER_OFF))
        else {
            // Each is one atomic step: a wish to have it on, set meanwhile, is never overwritten.
            l.setWishIf(com.baba.callvault.integrations.adb.UserWdWish.WANTS_OFF, com.baba.callvault.integrations.adb.UserWdWish.NONE, SafeLine.of(WdLines.WHY_CLEARED))
            l.setWishIf(com.baba.callvault.integrations.adb.UserWdWish.ASKING, com.baba.callvault.integrations.adb.UserWdWish.NONE, SafeLine.of(WdLines.WHY_CLEARED))
        }
    }

    private fun ledger() = com.baba.callvault.integrations.adb.WdLedger.of(appContext)

    /** "Keep Wireless debugging on for recording": off by default (2026-09-14); a switch the user turned off stays off. */
    fun isWirelessDebuggingEnforced() = getBoolean(Key.WD_ENFORCED, false)

    fun setWirelessDebuggingEnforced(enforced: Boolean) = setBoolean(Key.WD_ENFORCED, enforced)

    /** "Trust each Wi-Fi you join". BabApps #554: tri-state; unset follows [NetworkApprovalPolicy.effective] (on in standalone with offline recording). */
    fun isWifiNetworkAutoApproveEnabled() = com.baba.callvault.integrations.adb.NetworkApprovalPolicy.effective(
        wifiTrustExplicit(), getPrivilegedMode() == PrivilegedMode.STANDALONE, isOfflineRecordingEnabled(),
    )

    /** The stored choice: null while the user never chose (no migration write, 2.5.1's explicit values kept). */
    fun wifiTrustExplicit(): Boolean? = if (prefs.contains(Key.WD_AUTO_APPROVE_NETWORK.id)) getBoolean(Key.WD_AUTO_APPROVE_NETWORK, false) else null

    fun setWifiNetworkAutoApproveEnabled(enabled: Boolean) = setBoolean(Key.WD_AUTO_APPROVE_NETWORK, enabled)

    /**
     * Access points the Shizuku-mode approval has added to Android's trusted list (review N15) within the last
     * [APPROVED_ACCESS_POINT_TTL_MS], as salted one-way keys (`server.BssidPrivacy.key`), never addresses. Internal
     * state, not a setting; never exported. [nowMs] is wall-clock time.
     */
    fun getApprovedAccessPointKeys(nowMs: Long): Set<String> =
        approvedAccessPoints().filterValues { nowMs - it in 0 until APPROVED_ACCESS_POINT_TTL_MS }.keys

    /** Records [key] as approved at [nowMs]; drops expired ones, and the oldest past [MAX_APPROVED_ACCESS_POINTS]. */
    fun addApprovedAccessPointKey(key: String, nowMs: Long) {
        if (key.isBlank()) return
        val live = approvedAccessPoints().filterValues { nowMs - it in 0 until APPROVED_ACCESS_POINT_TTL_MS } + (key to nowMs)
        val kept = live.entries.sortedByDescending { it.value }.take(MAX_APPROVED_ACCESS_POINTS)
        setStringSet(Key.WD_APPROVED_AP_KEYS, kept.map { "${it.key}$APPROVED_AT_SEPARATOR${it.value}" }.toSet())
    }

    private fun approvedAccessPoints(): Map<String, Long> = getStringSet(Key.WD_APPROVED_AP_KEYS).mapNotNull { entry ->
        val key = entry.substringBefore(APPROVED_AT_SEPARATOR)
        val at = entry.substringAfter(APPROVED_AT_SEPARATOR, "").toLongOrNull() ?: return@mapNotNull null
        key to at
    }.toMap()

    /** Per-install salt for the access-point keys above. Created on first use; never leaves the phone but to the recorder. */
    fun getAccessPointKeySalt(): String {
        getString(Key.WD_AP_KEY_SALT)?.takeIf { it.isNotBlank() }?.let { return it }
        val bytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val salt = bytes.joinToString("") { "%02x".format(it) }
        setString(Key.WD_AP_KEY_SALT, salt)
        return salt
    }

    /**
     * The opt-in "Never turn Wireless debugging off" setting (#30 follow-up). Off by default: CallVault then
     * turns it off only if it turned it on. On: CallVault never turns it off, but may still turn it on.
     * A new key rather than the old `wd_disable_when_idle`, whose meaning is the opposite and which
     * [com.baba.callvault.integrations.adb.NetworkApprovalPolicy.alwaysAllow] still reads.
     */
    fun isWirelessDebuggingNeverTurnOff() = getBoolean(Key.WD_NEVER_TURN_OFF, false)

    fun setWirelessDebuggingNeverTurnOff(enabled: Boolean) = setBoolean(Key.WD_NEVER_TURN_OFF, enabled)

    /** BabApps #124: Wireless debugging only during calls (opt-in, built-in mode only); off for everyone who never chooses it. */
    fun isWirelessDebuggingDuringCalls() = getBoolean(Key.WD_DURING_CALLS, false)

    fun setWirelessDebuggingDuringCalls(enabled: Boolean) = setBoolean(Key.WD_DURING_CALLS, enabled)

    /** Sets whether logging features are enabled. */
    fun setLoggingEnabled(enabled: Boolean) = setBoolean(Key.LOGGING_ENABLED, enabled)

    /**
     * This install's random salt for the contact-name pseudonyms in the diagnostic log
     * ([com.baba.callvault.utils.LogRedaction.contactToken]). Generated once on first read and
     * persisted, like [getLoopbackAdbPort].
     *
     * It must be per-install and secret. A bare hash of a contact name is not a pseudonym: the space
     * of names people save in a phone is tiny, so "Mum" or "Dad" falls to a dictionary immediately,
     * and the debug report is written to be attached to a **public** GitHub issue. Salting makes the
     * tokens stable for one user — so their own log lines and their own past reports still correlate
     * — and meaningless to anyone comparing one user's report with another's.
     *
     * Losing it (uninstall/clear-data) only means new tokens differ from old ones. That is fine: it
     * wipes the log those tokens appeared in at the same time.
     */
    /** The stored log salt, or null when none exists yet. Never creates one (see [AppLogger.logSaltOf]). */
    fun peekLogPseudonymSalt(): String? = getString(Key.LOG_PSEUDONYM_SALT)?.takeIf { it.isNotBlank() }

    fun getLogPseudonymSalt(): String {
        getString(Key.LOG_PSEUDONYM_SALT)?.takeIf { it.isNotBlank() }?.let { return it }
        val bytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val salt = bytes.joinToString("") { "%02x".format(it) }
        setString(Key.LOG_PSEUDONYM_SALT, salt)
        return salt
    }

    /** Checks if debug features are enabled. */
    fun isDebugEnabled() = getBoolean(Key.DEBUG_ENABLED, DefaultsValue.DEBUG_ENABLED)
    
    /** Sets whether debug features are enabled. */
    fun setDebugEnabled(enabled: Boolean) = setBoolean(Key.DEBUG_ENABLED, enabled)

    /**
     * Drops the stored values of two maintainer test switches that no longer exist (BabApps item 126):
     * "skip mDNS when connecting" (#65) and "force Wi-Fi-call capture route" (#45). Nothing reads them any
     * more; clearing them keeps a phone that had one on from carrying a dead value, and a revert of the
     * removal starts from off. The key names stay in [Key] for that revert. Safe to call on every start.
     */
    fun clearRetiredTestSwitches() {
        prefs.edit {
            remove(Key.DEBUG_SKIP_MDNS_CONNECT.id)
            remove(Key.DEBUG_FORCE_WIFI_ROUTE.id)
        }
    }

    /** Gets the caller number override used for debugging. */
    fun getDebugCallerNumber() = getString(Key.DEBUG_CALLER_NUMBER, DefaultsValue.DEBUG_CALLER_NUMBER) ?: DefaultsValue.DEBUG_CALLER_NUMBER

    /** Sets the caller number override used for debugging. */
    fun setDebugCallerNumber(number: String) = setString(Key.DEBUG_CALLER_NUMBER, number)

    /** Whether developer options (the Debug section) have been unlocked via the hidden gesture. */
    fun isDeveloperModeUnlocked() = getBoolean(Key.DEVELOPER_MODE_UNLOCKED, DefaultsValue.DEVELOPER_MODE_UNLOCKED)

    /** Sets whether developer options are unlocked. */
    fun setDeveloperModeUnlocked(enabled: Boolean) = setBoolean(Key.DEVELOPER_MODE_UNLOCKED, enabled)

    // -------- Audio/Scrcpy Quality --------

    /** Gets the configured audio source for scrcpy integration. */
    fun getAudioSource() = getString(Key.AUDIO_SOURCE, DefaultsValue.AUDIO_SOURCE) ?: DefaultsValue.AUDIO_SOURCE
    
    /** Sets the configured audio source. */
    fun setAudioSource(source: String) = setString(Key.AUDIO_SOURCE, source)

    /** Gets the configured audio codec for scrcpy integration. */
    fun getAudioCodec() = getString(Key.AUDIO_CODEC, DefaultsValue.AUDIO_CODEC) ?: DefaultsValue.AUDIO_CODEC
    
    /** Sets the configured audio codec. */
    fun setAudioCodec(codec: String) = setString(Key.AUDIO_CODEC, codec)

    /** Gets the configured audio bitrate. */
    fun getAudioBitRate() = getInt(Key.AUDIO_BITRATE, DefaultsValue.AUDIO_BITRATE)

    /** Sets the configured audio bitrate. */
    fun setAudioBitRate(bitRate: Int) = setInt(Key.AUDIO_BITRATE, bitRate)

    /**
     * Whether to keep each side of a call on its own channel (#74). Off by default; when on, the
     * owned capture paths skip the mono downmix and encode stereo at [StereoBitRate]'s floor. Shizuku
     * mode always records stereo regardless, so the setting is shown greyed there.
     */
    fun getRecordStereo() = getBoolean(Key.RECORD_STEREO, DefaultsValue.RECORD_STEREO)

    /** Sets whether to keep each side of a call on its own channel. */
    fun setRecordStereo(enabled: Boolean) = setBoolean(Key.RECORD_STEREO, enabled)

    /**
     * Chooses the audio codec and brings a workable bit rate with it — issue #28c.
     *
     * **Why this is not just [setAudioCodec].** A bit rate that suits one codec need not suit another:
     * Opus is fine at 24 kbps, while AAC-LC at 48 kHz mono / 24 kbps is where hardware encoders start
     * refusing to configure, and a refused `configure()` used to mean a call that recorded nothing at
     * all. Settings adopted the new codec's recommended rate; the onboarding wizard did not, so a codec
     * chosen there kept the previous codec's rate. Both call this now.
     *
     * Only a real CHANGE of codec moves the rate — re-picking what is already selected leaves a rate the
     * user deliberately chose exactly where it is. An unrecognised key changes nothing at all.
     */
    fun chooseAudioCodec(codecKey: String) {
        val codec = runCatching { ScrcpyAudioCodec.fromKey(codecKey) }.getOrNull() ?: return
        if (getAudioCodec() == codec.cliKey) return
        setAudioCodec(codec.cliKey)
        setAudioBitRate(codec.defaultBitRate)
    }

    // -------- File Naming --------

    /** Gets the user configured file name template. */
    fun getFileNameTemplate() = getString(Key.FILE_NAME_TEMPLATE, DefaultsValue.FILE_NAME_TEMPLATE) ?: DefaultsValue.FILE_NAME_TEMPLATE

    /** Sets the user configured file name template. */
    fun setFileNameTemplate(template: String) = setString(Key.FILE_NAME_TEMPLATE, template)

    // -------- UI & Appearance --------

    /** Gets the current UI theme mode. */
    fun getThemeMode() = ThemeMode.fromKey(getString(Key.THEME_MODE, DefaultsValue.THEME_MODE.key))
    
    /** Sets the current UI theme mode. */
    fun setThemeMode(mode: ThemeMode) = setString(Key.THEME_MODE, mode.key)

    /** Checks if dynamic color (Material You) is enabled. */
    fun isDynamicColorEnabled() = getBoolean(Key.DYNAMIC_COLOR, DefaultsValue.DYNAMIC_COLOR)
    
    /** Sets whether dynamic color is enabled. */
    fun setDynamicColorEnabled(enabled: Boolean) = setBoolean(Key.DYNAMIC_COLOR, enabled)

    /**
     * Whether the transcript reader follows playback (#27): on lights the playing line and keeps it in
     * view; off lights nothing and never scrolls on its own. On by default, which is how it always behaved.
     */
    fun isTranscriptFollowPlayback() = getBoolean(Key.TRANSCRIPT_FOLLOW_PLAYBACK, true)

    fun setTranscriptFollowPlayback(follow: Boolean) = setBoolean(Key.TRANSCRIPT_FOLLOW_PLAYBACK, follow)

    /**
     * The raw key of the section of Home the user was last in, or null if they have never been
     * anywhere.
     *
     * Returns the string rather than a [HomeSection] on purpose. This value is written by whatever
     * build the user was last on, so it can name a section that no longer exists — deciding what to
     * do about that is [HomeSection.opening]'s job, and it cannot decide anything about a value
     * already silently turned into a default on the way out of here.
     */
    fun getLastHomeSectionKey(): String? = getString(Key.LAST_HOME_SECTION)

    /** Remembers the section of Home the user is in, so the next visit can reopen it. */
    fun setLastHomeSection(section: HomeSection) = setString(Key.LAST_HOME_SECTION, section.key)

    /**
     * The section the user chose as the page the app opens on (BabApps item 133), as a raw key.
     * Unset means the hub. Raw for the same reason as [getLastHomeSectionKey]: an imported or older
     * value may name nothing real, and [HomeSection.opening] turns that into the hub.
     */
    fun getStartPageKey(): String = getString(Key.START_PAGE) ?: HomeSection.Hub.key

    /** The mirrored app-language tag, or null to follow the phone ([Key.APP_LANGUAGE_TAG]). */
    fun getAppLanguageTag(): String? = getString(Key.APP_LANGUAGE_TAG)?.takeIf { it.isNotEmpty() }

    /** Mirrors the chosen app language; an empty tag clears it ("follow system"). */
    fun setAppLanguageTag(tag: String) =
        if (tag.isEmpty()) prefs.edit().remove(Key.APP_LANGUAGE_TAG.id).apply() else setString(Key.APP_LANGUAGE_TAG, tag)

    /** The remembered Home app filter ([com.baba.callvault.data.recordings.CallOrigin.key]), or null for every origin. */
    fun getHomeAppFilter(): String? = getString(Key.HOME_APP_FILTER)?.takeIf { it.isNotEmpty() }

    /** Remembers the Home app filter; null clears it. */
    fun setHomeAppFilter(key: String?) =
        if (key == null) prefs.edit().remove(Key.HOME_APP_FILTER.id).apply() else setString(Key.HOME_APP_FILTER, key)

    /** Sets the page the app opens on. */
    fun setStartPage(section: HomeSection) = setString(Key.START_PAGE, section.key)

    /** Checks if toast notifications are enabled. */
    fun isShowToastsEnabled() = getBoolean(Key.SHOW_TOASTS, DefaultsValue.SHOW_TOASTS)

    /** Sets whether toast notifications are enabled. */
    fun setShowToastsEnabled(enabled: Boolean) = setBoolean(Key.SHOW_TOASTS, enabled)

    // ----- Export / import -----

    /**
     * Serialises the exportable settings ([EXPORTABLE_KEYS]) to a JSON string. Each value carries its
     * type so an import restores it faithfully (an Int imported as a Long, or vice versa, would crash
     * `SharedPreferences` on the next read). Device-specific settings are never included.
     */
    fun exportToJson(): String {
        val settings = JSONObject()
        val all = prefs.all
        for (key in EXPORTABLE_KEYS) {
            val v = all[key] ?: continue
            val entry = JSONObject()
            when (v) {
                is Boolean -> entry.put("type", "bool").put("value", v)
                is Int -> entry.put("type", "int").put("value", v)
                is Long -> entry.put("type", "long").put("value", v)
                is String -> entry.put("type", "string").put("value", v)
                is Set<*> -> entry.put("type", "set").put("value", JSONArray(v.map { it.toString() }))
                else -> continue
            }
            settings.put(key, entry)
        }
        return JSONObject()
            .put("app", "CallVault")
            .put("format", 1)
            .put("settings", settings)
            .toString(2)
    }

    /**
     * Applies every acceptable setting of a JSON string produced by [exportToJson] (G09-A: through [SettingsImportPlan], so each
     * value is checked against [SettingsSchema] before anything is written). Only [EXPORTABLE_KEYS] are applied; any other key
     * is ignored, so a tampered or old file can never set device-specific state. The Settings screen asks about the settings
     * that delete more first and calls [SettingsImportPlan.applyPinned] itself; this is the "import everything" path.
     *
     * @return the number of settings applied, or -1 if the JSON could not be parsed.
     */
    fun importFromJson(json: String): Int =
        when (val outcome = SettingsImportPlan.applyPinned(this, SettingsImportPlan.build(json, currentSettings()), emptySet())) {
            is SettingsImportPlan.Outcome.Applied -> outcome.count
            SettingsImportPlan.Outcome.Unreadable -> -1
            else -> 0
        }

    /** The exportable settings as stored now, in the stored type. A snapshot: it does not follow later writes. */
    fun currentSettings(): Map<String, Any?> = prefs.all.filterKeys { it in EXPORTABLE_KEYS }

    /**
     * Writes [values] (already checked by [SettingsSchema]) in ONE edit, so either all of them land or none does.
     * @return false when the write threw; nothing was written then.
     */
    fun applySettings(values: Map<String, Any>): Boolean = runCatching {
        for (key in values.keys) require(key in EXPORTABLE_KEYS) { "not an exported setting" }
        commitWithFreeze(values)
    }.isSuccess

    /** The preferences as stored now (every key, stored type). A snapshot: it does not follow later writes. */
    fun rawValues(): Map<String, Any?> = prefs.all

    /** A filter setter: the filter value and the freeze window go in ONE commit (design 3.5), so either both land or neither. */
    private fun writeFilter(key: String, value: Any) = commitWithFreeze(mapOf(key to value))

    /** W1: writes [value] under [key] only while the stored value is still [expected] (the caller re-read it on the writing thread). */
    fun writeBackIfUnchanged(key: String, expected: Any?, value: Any): Boolean {
        if (prefs.all[key] != expected) return false
        return applySettings(mapOf(key to value))
    }

    /** Opens the freeze window for filters that were already unreadable when this version was installed (design 3.5). */
    fun openFreezeWindowAtUpdate(units: Set<String>) {
        writeFreezeWindow(mapOf(DistributionFreeze.SINCE to lastUpdateMs(), DistributionFreeze.UNITS to units.sorted().joinToString(",")))
    }

    /**
     * The card's answer for the freeze window: [values] (a filter written known, or nothing) and the judged window go in ONE
     * commit, so either both land or neither does. A window never written is opened at the update time (never "ended, no review").
     */
    fun answerFreezeWindow(values: Map<String, Any>): Boolean = runCatching {
        val before = prefs.all
        val window = LinkedHashMap(DistributionFreeze.reviewedWindow(System.currentTimeMillis()))
        if (before[DistributionFreeze.SINCE] !is Long) window[DistributionFreeze.SINCE] = lastUpdateMs()
        commitWithFreeze(values, window)
    }.isSuccess

    /** "Keep safe value": the key goes, so the reader's own default reads (an exported key only). */
    fun removeSetting(key: String): Boolean = runCatching {
        require(key in EXPORTABLE_KEYS) { "not an exported setting" }
        prefs.edit().remove(key).apply()
    }.isSuccess

    /** Writes the freeze window keys alone, in one commit (the card's answer, the lift's clear, the per-start opening). */
    fun writeFreezeWindow(window: Map<String, Any?>) = commitWithFreeze(emptyMap(), window)

    private fun commitWithFreeze(values: Map<String, Any>, extraWindow: Map<String, Any?> = emptyMap()) {
        val before = prefs.all
        val window = if (extraWindow.isNotEmpty()) extraWindow
        else DistributionFreeze.windowAfter(before, values, System.currentTimeMillis(), lastUpdateMs())
        val editor = prefs.edit()
        for ((key, value) in values) putTyped(editor, key, value)
        for ((key, value) in window) if (value == null) editor.remove(key) else putTyped(editor, key, value)
        editor.apply()
    }

    private fun putTyped(editor: android.content.SharedPreferences.Editor, key: String, value: Any) {
        when (value) {
            is Boolean -> editor.putBoolean(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            is String -> editor.putString(key, value)
            is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
            else -> error("unsupported type")
        }
    }

    private fun lastUpdateMs(): Long = runCatching {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).lastUpdateTime
    }.getOrDefault(System.currentTimeMillis())

}
