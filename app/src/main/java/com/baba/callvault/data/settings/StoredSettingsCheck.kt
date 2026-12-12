/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.scrcpy.AudioSettingResolver

/**
 * The exportable settings whose stored value is not in the type their reader reads, or that name a codec or source this
 * version does not know (G09-A H1, design 3.4 step 3). Pure: the Home card, the per-start line and the write-back all use it.
 * The list is DERIVED from the stored values each time, so it needs no flag and clears itself once a key reads cleanly.
 */
object StoredSettingsCheck {

    enum class StoredType { BOOLEAN, INT, LONG, STRING, SET, FLOAT_OR_NULL, UNKNOWN_FORMAT }

    /**
     * [reading] is the unambiguous reading in the reader's type (or null when there is none); [deleting] keys have one for the
     * card's "Use" (behind a confirm) but are never written back.
     */
    data class Unreadable(val key: String, val stored: StoredType, val reading: Any?, val deleting: Boolean, val shown: Any? = null)

    fun typeOf(value: Any?): StoredType = when (value) {
        is Boolean -> StoredType.BOOLEAN
        is Int -> StoredType.INT
        is Long -> StoredType.LONG
        is String -> StoredType.STRING
        is Set<*> -> StoredType.SET
        else -> StoredType.FLOAT_OR_NULL
    }

    fun list(raw: Map<String, *>, sdk: Int): List<Unreadable> {
        val out = ArrayList<Unreadable>()
        for ((key, rule) in SettingsSchema.RULES) {
            if (!raw.containsKey(key)) continue
            val value = raw[key]
            val deleting = key in DeletingSettings.KEYS
            if (!fits(rule.family, value)) {
                out += Unreadable(key, typeOf(value), reading(key, rule, value), deleting, value)
            } else if (key == AUDIO_CODEC && AudioSettingResolver.codec(value as String).kind == AudioSettingResolver.Kind.UNKNOWN) {
                out += Unreadable(key, StoredType.UNKNOWN_FORMAT, null, false, value)
            } else if (key == AUDIO_SOURCE && AudioSettingResolver.source(value as String, sdk).kind == AudioSettingResolver.Kind.UNKNOWN) {
                out += Unreadable(key, StoredType.UNKNOWN_FORMAT, null, false, value)
            }
        }
        return out
    }

    /**
     * What "Keep" writes: exactly what the readers use for [item] right now, in the reader's type. A deleting key its
     * keep-everything value; any other key its unambiguous reading, else the switch fallback (true for a recording switch), else
     * null (= remove, because the key's own default is what the reader falls back to). Keep never changes what the app is doing.
     */
    fun valueToKeep(item: Unreadable): Any? = keepValue(item.key) ?: item.reading ?: UnreadableSettings.boolFallback(item.key)

    /** The keep-everything value of a deleting key, or null for any other key. */
    fun keepValue(key: String): Any? = when (key) {
        DeletingSettings.RETENTION_LINKED -> false
        DeletingSettings.RETENTION_LOCAL, DeletingSettings.RETENTION_DRIVE, DeletingSettings.MIN_DURATION -> 0
        DeletingSettings.STORAGE_CAP -> 0L
        DeletingSettings.AFTER_CALL_MODE -> AppPreferences.AfterCallMode.KEEP.key
        DeletingSettings.AFTER_CALL_UNANSWERED -> AppPreferences.AfterCallUnanswered.KEEP.key
        // #539: what PreferencesTrashSettings reads an unreadable value as (never Off, which would make deletes permanent).
        DeletingSettings.TRASH_KEEP_DAYS -> com.baba.callvault.data.trash.TrashSettings.DEFAULT_KEEP_DAYS
        DeletingSettings.DELETE_DEFAULT -> com.baba.callvault.data.trash.DeleteDefault.ASK.key
        else -> null
    }

    private fun fits(family: SettingsSchema.Family, value: Any?): Boolean = when (family) {
        SettingsSchema.Family.BOOL -> value is Boolean
        SettingsSchema.Family.INT -> value is Int
        SettingsSchema.Family.LONG -> value is Long
        SettingsSchema.Family.STRING -> value is String
        SettingsSchema.Family.SET -> value is Set<*>
    }

    /** The one reading that cannot mean anything else: "true"/"false", a number in the key's range, a JSON-array of strings. */
    private fun reading(key: String, rule: SettingsSchema.Rule, value: Any?): Any? {
        val read: Any? = when (rule.family) {
            SettingsSchema.Family.BOOL -> (value as? String)?.let { if (it == "true") true else if (it == "false") false else null }
            SettingsSchema.Family.INT -> when (value) {
                is Long -> value.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
                is String -> value.toIntOrNull()
                else -> null
            }
            SettingsSchema.Family.LONG -> when (value) {
                is Int -> value.toLong()
                is String -> value.toLongOrNull()
                else -> null
            }
            SettingsSchema.Family.STRING -> null
            SettingsSchema.Family.SET -> UnreadableSettings.setOrNull(key, value)
        }
        return read?.takeIf { rule.accepts(it) }
    }

    private const val AUDIO_CODEC = "audio_codec"
    private const val AUDIO_SOURCE = "audio_source"
}
