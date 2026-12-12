/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import org.json.JSONArray

/**
 * What a getter returns when the stored value is not in the type the getter reads (G09-A, design §3.3-3.4, BabApps N2-022).
 *
 * `SharedPreferences.getInt` and friends THROW on a value of another type, and a 2.5.1 settings import could store any type.
 * A throw on the call path (`auto_record_incoming` stored as an Int) stops recording. So a getter that meets the wrong type
 * asks here instead:
 *  1. an UNAMBIGUOUS reading, for keys that do not delete: the strings "true" / "false" as a boolean, a numeric string or a
 *     number of the other width as a number (only when it passes the key's schema rule), a JSON-array string as a set;
 *  2. otherwise the value that keeps MORE: recording switches ON, skip switches OFF, every deleting setting OFF.
 * A deleting setting is never converted: a stored 45 under `retention_local_days` as a Long could be anything.
 * Pure: reads only what it is handed (the in-memory preferences map), takes no lock, writes no log line.
 */
object UnreadableSettings {

    /** Switches that record: an unreadable value must not stop a call being recorded. */
    private val RECORD_SCOPE_ON = setOf(
        "carrier_recording_enabled", "auto_record_incoming", "auto_record_outgoing", "voip_recording_enabled", "voip_auto_start",
    )

    /** Switches that skip, delete or record less when on: an unreadable value keeps them off. */
    private val KEEP_MORE_OFF = setOf(
        "record_from_answer", "ignore_anonymous_incoming", "ignore_cross_country_incoming", "ignore_cross_country_outgoing",
        DeletingSettings.RETENTION_LINKED,
    )

    /**
     * What a switch reads as when its stored value is not a Boolean and not an unambiguous "true"/"false": true for a recording
     * switch, false for a skip or delete switch, null for any other key (its own default applies). The ONE place both [bool] and the
     * card's "Keep" ask, so Keep can never write something the reader was not already using.
     */
    fun boolFallback(key: String): Boolean? = when (key) {
        in RECORD_SCOPE_ON -> true
        in KEEP_MORE_OFF -> false
        else -> null
    }

    fun bool(key: String, raw: Any?, default: Boolean): Boolean {
        if (key !in DeletingSettings.KEYS) {
            if (raw == "true") return true
            if (raw == "false") return false
        }
        return boolFallback(key) ?: default
    }

    fun int(key: String, raw: Any?, default: Int): Int {
        if (key in DeletingSettings.KEYS) return 0
        val number = when (raw) {
            is Long -> raw.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
            is String -> raw.toIntOrNull()
            else -> null
        }
        return if (number != null && SettingsSchema.RULES[key]?.accepts?.invoke(number) == true) number else default
    }

    fun long(key: String, raw: Any?, default: Long): Long {
        if (key in DeletingSettings.KEYS) return 0L
        val number = when (raw) {
            is Int -> raw.toLong()
            is String -> raw.toLongOrNull()
            else -> null
        }
        return if (number != null && SettingsSchema.RULES[key]?.accepts?.invoke(number) == true) number else default
    }

    /** A string setting stored as another type: its default (an enum key falls back to its own default in its reader). */
    fun string(@Suppress("UNUSED_PARAMETER") key: String, @Suppress("UNUSED_PARAMETER") raw: Any?, default: String?): String? = default

    fun set(key: String, raw: Any?, default: Set<String>): Set<String> = setOrNull(key, raw) ?: default

    /** The set a stored value reads as (a real set, or a JSON-array string that passes the key's rule), or null when it is neither. */
    fun setOrNull(key: String, raw: Any?): Set<String>? {
        val parsed: Set<String> = when (raw) {
            is Set<*> -> raw.filterIsInstance<String>().toSet().takeIf { it.size == raw.size } ?: return null
            is String -> runCatching {
                val array = JSONArray(raw)
                (0 until array.length()).map { array.get(it) as? String ?: return null }.toSet()
            }.getOrNull() ?: return null
            else -> return null
        }
        return parsed.takeIf { SettingsSchema.RULES[key]?.accepts?.invoke(it) == true }
    }
}
