/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.content.Context
import com.baba.callvault.system.health.OemKillNotice.State

/**
 * What [OemKillNotice] keeps between starts: one small private file, like the exit cards' (a per-phone nag state, not backed up). Every write is a
 * `commit()` and is called off the main thread; a write that fails returns false and the caller leaves its mark unset (the card then shows again).
 */
object OemKillStore {

    /** The marks, as closed words for the line that says one was not saved. */
    enum class Mark { DISMISSED, SCREEN, HELD, NOTIFIED, LOGGED }


    private const val FILE = "cv_oem_kill"
    private const val KEY_DISMISSED = "dismissed_at"
    private const val KEY_SCREEN = "screen_opened_at"
    private const val KEY_HELD = "held_since"
    private const val KEY_NOTIFIED = "notified_at"
    private const val KEY_LOGGED = "logged_kill_at"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun load(context: Context): State = prefs(context).let {
        State(
            cardDismissedAt = it.getLong(KEY_DISMISSED, 0L),
            screenOpenedAt = it.getLong(KEY_SCREEN, 0L),
            heldSince = it.getLong(KEY_HELD, 0L),
            lastNotifiedAt = it.getLong(KEY_NOTIFIED, 0L),
        )
    }

    fun dismiss(context: Context, newestKillAt: Long): Boolean = put(context, KEY_DISMISSED, newestKillAt)

    /** One edit: a tap restarts the held check, and a crash cannot leave the new tap with the old held mark (Kotlin L2). */
    fun markScreenOpened(context: Context, nowMs: Long): Boolean = try {
        prefs(context).edit().putLong(KEY_SCREEN, nowMs).putLong(KEY_HELD, 0L).commit()
    } catch (e: Exception) {
        false
    }

    fun markHeld(context: Context, nowMs: Long): Boolean = put(context, KEY_HELD, nowMs)

    /** Only after the notification was handed to the system. */
    fun markNotified(context: Context, nowMs: Long): Boolean = put(context, KEY_NOTIFIED, nowMs)

    /** The newest kill whose always-on line was written, so a restart does not repeat it. */
    fun loggedKillAt(context: Context): Long = prefs(context).getLong(KEY_LOGGED, 0L)

    fun markLogged(context: Context, killAt: Long): Boolean = put(context, KEY_LOGGED, killAt)

    private fun put(context: Context, key: String, value: Long): Boolean = try {
        prefs(context).edit().putLong(key, value).commit()
    } catch (e: Exception) {
        false
    }
}
