/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The recorder's write of one `adb_*` global setting as the shell (BabApps #407).
 *
 * Android 17 QPR3 Beta 3 and later asks an app that writes `adb_wifi_enabled` or `adb_enabled` for MANAGE_DEBUGGING, which
 * the shell holds. So the app asks its live recorder, in either host. The list of keys and the shape of each value are
 * checked HERE, on the recorder's side of the binder: the app can only name a setting from this list, never a command.
 * Nothing is written while a recording is running.
 */
internal object DebuggingSettingWrite {

    const val OK = "ok"
    const val REFUSED = "refused"
    const val FAILED = "failed"

    /** The setting already holds the value: nothing was written (BabApps #411). */
    const val ALREADY = "already"

    /** Prefix of the answer for a write held back by a recording, which the app must not retry by another route. */
    const val REFUSED_CALL_PREFIX = "refused: call in progress"

    private val SWITCHES = setOf("adb_wifi_enabled", "adb_enabled", "allow_charging_adb")
    private const val CONNECTION_TIME = "adb_allowed_connection_time"
    private const val MAX_TIME_DIGITS = 12
    private val TIME_VALUE by lazy { Regex("[0-9]{1,$MAX_TIME_DIGITS}") }

    /** Why [key] = [value] may not be written, or null when it may. */
    fun refusal(key: String?, value: String?): String? = when {
        key == null || value == null -> "$REFUSED: key or value missing"
        key in SWITCHES -> if (value == "0" || value == "1") null else "$REFUSED: $key takes 0 or 1"
        key == CONNECTION_TIME -> if (TIME_VALUE.matches(value)) null else "$REFUSED: $key takes milliseconds as digits"
        else -> "$REFUSED: key not allowed"
    }

    /**
     * Checks, then writes through [put] (exit code and output, or null when the command did not run or finish), and
     * answers [OK], `refused: ...` or `failed: ...`.
     */
    fun run(
        key: String?,
        value: String?,
        busyReason: () -> String?,
        put: (String, String) -> Pair<Int, String>?,
        current: (String) -> String? = { null },
    ): String {
        refusal(key, value)?.let { return it }
        busyReason()?.let { return "$REFUSED_CALL_PREFIX ($it)" }
        // Read before write: on Samsung a write of the value a switch already holds restarts adbd (BabApps #411). Only a read that
        // says exactly the value skips the write; an unreadable value ("null", unset, a failed read) writes as asked.
        if (key in SWITCHES) {
            val now = try { current(key!!)?.trim() } catch (e: Exception) { null }
            if (now == value) return "$ALREADY: $key is already $value; nothing written"
        }
        val result = try {
            put(key!!, value!!)
        } catch (e: Exception) {
            return "$FAILED: ${e.javaClass.simpleName}: ${e.message}"
        } ?: return "$FAILED: the command did not run or did not finish"
        val (code, output) = result
        return if (code == 0 && output.isBlank()) OK else "$FAILED: exit $code: ${output.trim()}"
    }
}
