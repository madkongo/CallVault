/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data

import android.content.Context
import androidx.core.content.edit

/**
 * The "Ask keep or delete" timeout settings (BabApps #468 / #548, GitHub #94), kept out of [AppPreferences] (a file with a size
 * ceiling). They live in the same preferences file under the same exported keys, so settings export, import and the schema see them.
 * Writes go through [AppPreferences.applySettings] (one edit, checked against the export list).
 */
object AfterCallPrefs {
    /** "Decide after": the default is today's 24 hours. Only 1, 6, 24, 72 and 168 are real choices (AfterCallPolicy.delayHoursOf). */
    const val DEFAULT_HOURS = 24

    /** Back up waiting calls right away: on, so a held call is never the phone's only copy. */
    const val DEFAULT_BACKUP_WHILE_WAITING = true

    /** Also ask when CallVault is opened: opt-in. */
    const val DEFAULT_ASK_ON_OPEN = false

    private const val KEY_SINCE = "after_call_unanswered_since"
    private const val KEY_HOURS = "after_call_unanswered_hours"
    private const val KEY_BACKUP = "after_call_backup_while_waiting"
    private const val KEY_ON_OPEN = "after_call_ask_on_open"
    private const val KEY_WAITLIST_SNOOZE = "after_call_waitlist_snooze_until"

    /** When a stricter "If I don't answer" took effect (wall clock ms); 0 = never. Internal, never exported. */
    fun sinceMs(context: Context): Long =
        context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE).getLong(KEY_SINCE, 0L)

    fun setSinceMs(context: Context, atMs: Long) =
        // commit(), not apply(): this is the anchor of a stricter delete, so it must be on disk before that setting is.
        context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE).edit(commit = true) { putLong(KEY_SINCE, atMs) }

    /**
     * "Later" on the waiting-calls screen: not shown on open before this time (wall clock ms); 0 = no snooze. Internal, never
     * exported: a snooze is about this phone's clock and this moment.
     */
    fun waitlistSnoozeUntilMs(context: Context): Long =
        context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE).getLong(KEY_WAITLIST_SNOOZE, 0L)

    fun setWaitlistSnoozeUntilMs(context: Context, atMs: Long) =
        context.getSharedPreferences(AppPreferences.PREFS_FILE, Context.MODE_PRIVATE).edit { putLong(KEY_WAITLIST_SNOOZE, atMs) }

    internal fun hours(prefs: AppPreferences): Int = (prefs.rawValues()[KEY_HOURS] as? Int) ?: DEFAULT_HOURS
    internal fun backup(prefs: AppPreferences): Boolean = (prefs.rawValues()[KEY_BACKUP] as? Boolean) ?: DEFAULT_BACKUP_WHILE_WAITING
    internal fun onOpen(prefs: AppPreferences): Boolean = (prefs.rawValues()[KEY_ON_OPEN] as? Boolean) ?: DEFAULT_ASK_ON_OPEN
    internal fun write(prefs: AppPreferences, key: String, value: Any) = prefs.applySettings(mapOf(key to value))
    internal fun setHours(prefs: AppPreferences, hours: Int) = write(prefs, KEY_HOURS, hours)
    internal fun setBackup(prefs: AppPreferences, on: Boolean) = write(prefs, KEY_BACKUP, on)
    internal fun setOnOpen(prefs: AppPreferences, on: Boolean) = write(prefs, KEY_ON_OPEN, on)
}

/** The stored period in hours exactly as written. Read it through AfterCallPolicy.delayHoursOf, which refuses unknown values. */
fun AppPreferences.getAfterCallUnansweredHours(): Int = AfterCallPrefs.hours(this)
fun AppPreferences.setAfterCallUnansweredHours(hours: Int) { AfterCallPrefs.setHours(this, hours) }

/** Whether a call waiting for its answer is backed up to Drive at call end. */
fun AppPreferences.isAfterCallBackupWhileWaiting(): Boolean = AfterCallPrefs.backup(this)
fun AppPreferences.setAfterCallBackupWhileWaiting(enabled: Boolean) { AfterCallPrefs.setBackup(this, enabled) }

/** Whether opening CallVault lists the calls still waiting for an answer. */
fun AppPreferences.isAfterCallAskOnOpen(): Boolean = AfterCallPrefs.onOpen(this)
fun AppPreferences.setAfterCallAskOnOpen(enabled: Boolean) { AfterCallPrefs.setOnOpen(this, enabled) }
