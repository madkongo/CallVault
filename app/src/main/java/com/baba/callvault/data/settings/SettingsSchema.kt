/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import android.os.Build
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.SyncScheduleMode
import com.baba.callvault.data.TranscriptionMode
import com.baba.callvault.integrations.scrcpy.AUDIO_BIT_RATE_OPTIONS
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioCodec
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioSource
import com.baba.callvault.transcription.TranscriptionLanguageChoice
import com.baba.callvault.transcription.model.TranscriptionModel
import com.baba.callvault.ui.navigation.HomeSection
import com.baba.callvault.utils.CustomFileNameTemplate
import org.json.JSONArray
import org.json.JSONObject

/**
 * One rule per exported setting (G09-A, design §2.2): what a settings FILE may put under that key. A value that the reader of
 * that key could not read back, or that is out of the range the app can honour, is refused before anything is written, so a
 * file from another build can never stop recording or crash Settings (review C84, BabApps N2-022).
 *
 * The schema is pure: it looks at the file's entry and never at stored state. Whether an accepted value deletes more than the
 * stored one is decided by [DeletingSettings].
 */
object SettingsSchema {

    /** The Kotlin type the reader of a key stores, so a number is converted to it. */
    enum class Family { BOOL, INT, LONG, STRING, SET }

    /** A closed set of strings, a range or a check: what one key accepts. */
    class Rule(val family: Family, val accepts: (Any) -> Boolean)

    sealed interface Parsed {
        data class Accepted(val key: String, val value: Any) : Parsed
        data class Skipped(val key: String, val reason: Reason) : Parsed
    }

    /** Why a file entry was not accepted. The name is logged, never the value. */
    enum class Reason(val word: String) {
        NOT_EXPORTED("not_exported"),
        WRONG_TYPE("wrong_type"),
        NOT_ALLOWED("not_allowed"),
        OUT_OF_RANGE("out_of_range"),
        UNREADABLE("unreadable"),
        INCONSISTENT("inconsistent"),
    }

    const val MAX_SET_ITEMS = 20_000
    const val MAX_SET_ITEM_LENGTH = 256
    private const val MAX_RETENTION_DAYS = 36_500
    private const val MAX_BATCH_LIMIT = 10_000
    private const val MAX_MIN_DURATION_SECONDS = 3_600

    private fun bool() = Rule(Family.BOOL) { it is Boolean }
    private fun oneOf(values: Set<String>) = Rule(Family.STRING) { it is String && it in values }
    private fun ints(range: IntRange) = Rule(Family.INT) { it is Int && it in range }
    private fun intsOneOf(values: Collection<Int>) = Rule(Family.INT) { it is Int && it in values }
    private fun longs(range: LongRange) = Rule(Family.LONG) { it is Long && it in range }
    private fun strings(check: (String) -> Boolean) = Rule(Family.STRING) { it is String && check(it) }
    private fun stringSet() = Rule(Family.SET) { value ->
        value is Set<*> && value.size <= MAX_SET_ITEMS && value.all { it is String && it.length <= MAX_SET_ITEM_LENGTH }
    }

    /** The audio sources the Settings row offers on this API (the non-debug ones in range). */
    fun offeredAudioSources(sdk: Int): Set<String> =
        ScrcpyAudioSource.entries
            .filter { !it.isDebugOnly && sdk >= it.minApi && (it.maxApi == null || sdk <= it.maxApi) }
            .map { it.cliKey }.toSet()

    private val BOOLEAN_KEYS = listOf(
        "carrier_recording_enabled", "auto_record_incoming", "auto_record_outgoing", "record_from_answer",
        "ignore_anonymous_incoming", "ignore_cross_country_incoming", "ignore_cross_country_outgoing",
        "voip_apply_ignored_contacts", "record_stereo", "show_sim_label", "dynamic_color", "show_toasts",
        "vibration_enabled", "retention_linked", "write_metadata_file", "write_transcript_sidecar", "hide_recordings",
        "keep_originals_after_merge", "backup_other_audio", "drive_wifi_only", "transcription_requires_charging",
        "after_call_backup_while_waiting", "after_call_ask_on_open", "transcription_confirm_before_run", "transcription_ask_language", "summary_confirm_requirements",
        "voip_recording_enabled", "voip_auto_start", "wifi_both_sides", "update_check_enabled",
    )

    private val ENUM_KEYS: Map<String, Set<String>> = mapOf(
        "after_call_mode" to AppPreferences.AfterCallMode.entries.map { it.key }.toSet(),
        "after_call_ask_style" to AppPreferences.AfterCallAskStyle.entries.map { it.key }.toSet(),
        "after_call_unanswered" to AppPreferences.AfterCallUnanswered.entries.map { it.key }.toSet(),
        "theme_mode" to AppPreferences.ThemeMode.entries.map { it.key }.toSet(),
        "ignore_contacts_mode_incoming" to AppPreferences.IgnoreContactsMode.entries.map { it.key }.toSet(),
        "ignore_contacts_mode_outgoing" to AppPreferences.IgnoreContactsMode.entries.map { it.key }.toSet(),
        "sync_schedule_mode" to SyncScheduleMode.entries.map { it.key }.toSet(),
        "transcription_mode" to TranscriptionMode.entries.map { it.key }.toSet(),
        "audio_codec" to ScrcpyAudioCodec.entries.map { it.cliKey }.toSet(),
        "start_page" to HomeSection.entries.map { it.key }.toSet(),
        "transcription_model_id" to TranscriptionModel.entries.map { it.id }.toSet(),
        "delete_default" to com.baba.callvault.data.trash.DeleteDefault.entries.map { it.key }.toSet(),
    )

    private val SUPPORTED_LANGUAGES = TranscriptionLanguageChoice.SUPPORTED.toSet()

    /** Every exported key with the rule for it. [SettingsSchemaTest] fails when this and the export list drift apart. */
    val RULES: Map<String, Rule> by lazy {
        val rules = LinkedHashMap<String, Rule>()
        BOOLEAN_KEYS.forEach { rules[it] = bool() }
        ENUM_KEYS.forEach { (key, values) -> rules[key] = oneOf(values) }
        rules["audio_source"] = strings { it in offeredAudioSources(Build.VERSION.SDK_INT) }
        rules["transcription_language"] = strings { it == TranscriptionLanguageChoice.AUTO || it in SUPPORTED_LANGUAGES }
        rules["summary_language"] = strings { it in SUPPORTED_LANGUAGES }
        rules["file_name_template"] = strings { CustomFileNameTemplate.problemOf(it) == null }
        rules["after_call_unanswered_hours"] = intsOneOf(com.baba.callvault.services.recording.aftercall.AfterCallPolicy.DELAY_HOURS)
        rules["audio_bitrate"] = intsOneOf(AUDIO_BIT_RATE_OPTIONS)
        rules["retention_local_days"] = ints(0..MAX_RETENTION_DAYS)
        rules["retention_drive_days"] = ints(0..MAX_RETENTION_DAYS)
        rules["retention_time_hour"] = ints(0..23)
        rules["retention_time_minute"] = ints(0..59)
        rules["sync_time_hour"] = ints(0..23)
        rules["sync_time_minute"] = ints(0..59)
        rules["transcription_hour"] = ints(0..23)
        rules["transcription_minute"] = ints(0..59)
        rules["sync_day_of_week"] = ints(1..7)
        rules["transcription_batch_limit"] = ints(0..MAX_BATCH_LIMIT)
        rules["min_duration_seconds"] = ints(0..MAX_MIN_DURATION_SECONDS)
        rules["trash_keep_days"] = intsOneOf(com.baba.callvault.data.trash.TrashSettings.KEEP_CHOICES)
        rules["storage_cap_bytes"] = longs(0L..Long.MAX_VALUE)
        listOf(
            "ignored_contacts_incoming", "ignored_contacts_outgoing", "record_only_contacts_incoming",
            "record_only_contacts_outgoing", "voip_excluded_packages", "voip_user_call_apps",
        ).forEach { rules[it] = stringSet() }
        rules
    }

    /** What a file entry's `type` word may declare for a rule of [family]. */
    private fun declaredTypeFits(declared: String, family: Family): Boolean = when (family) {
        Family.BOOL -> declared == "bool"
        Family.INT -> declared == "int"
        Family.LONG -> declared == "long"
        Family.STRING -> declared == "string"
        Family.SET -> declared == "set"
    }

    /**
     * Reads one entry of a settings file under [key]. A number must be a Kotlin Int or Long (a Double, a numeric String or a
     * Boolean is refused); a Boolean must be a Boolean; the platform's own coercions (`getBoolean("true")`, `getInt("45")`)
     * are never used.
     */
    fun parse(key: String, entry: JSONObject): Parsed {
        val rule = RULES[key] ?: return Parsed.Skipped(key, Reason.NOT_EXPORTED)
        if (!declaredTypeFits(entry.optString("type"), rule.family)) return Parsed.Skipped(key, Reason.WRONG_TYPE)
        val value: Any = when (rule.family) {
            Family.BOOL -> entry.opt("value") as? Boolean
            Family.STRING -> entry.opt("value") as? String
            Family.INT -> (entry.opt("value") as? Number)?.takeIf { it is Int || it is Long }?.toLong()?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
            Family.LONG -> (entry.opt("value") as? Number)?.takeIf { it is Int || it is Long }?.toLong()
            Family.SET -> readSet(entry.opt("value"))
        } ?: return Parsed.Skipped(key, Reason.WRONG_TYPE)
        if (!rule.accepts(value)) {
            return Parsed.Skipped(key, if (rule.family == Family.INT || rule.family == Family.LONG) Reason.OUT_OF_RANGE else Reason.NOT_ALLOWED)
        }
        return Parsed.Accepted(key, value)
    }

    private fun readSet(raw: Any?): Set<String>? {
        val array = raw as? JSONArray ?: return null
        if (array.length() > MAX_SET_ITEMS) return null
        val out = LinkedHashSet<String>()
        for (i in 0 until array.length()) out.add(array.opt(i) as? String ?: return null)
        return out
    }
}
