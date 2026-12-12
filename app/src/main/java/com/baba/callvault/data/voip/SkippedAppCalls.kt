/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.voip

import android.content.Context
import com.baba.callvault.utils.DurablePrefs

/**
 * App calls that were not recorded because their app is switched off, one Home row per package (G03-A, BabApps #433
 * comment 1, §2.3, M11.3): "Not recorded: <App> is switched off for recording", with Turn on and Keep off.
 *
 * Written only after a CONFIRMED skip (two agreeing reads), on the start worker, with commit(). Turn on switches the app on
 * and removes its row. Keep off removes the row and keeps it silent for that package until the user changes that app's
 * switch again ([onSwitchChanged]). A row otherwise expires after [ROW_DAYS] days. Device-local: never exported (G09,
 * appendix B: `voip_skipped_app_calls`).
 *
 * Stored as one string set of `<pkg>|<lastSkipMs>` rows and one of silenced packages; each writer changes only its own
 * entry under the class lock, so a load-modify-save never overwrites another writer's change.
 */
@DurablePrefs(offMain = "the start worker (note, retract) and the Home card's viewModelScope IO launch (turnOn, keepOff, rows)")
object SkippedAppCalls {

    const val PREFS = "voip_skipped_app_calls"
    private const val KEY_ROWS = "rows"
    private const val KEY_SILENCED = "silenced"
    const val ROW_DAYS = 7L
    private const val DAY_MS = 24L * 60 * 60 * 1000

    data class Row(val pkg: String, val lastSkipMs: Long)

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** A confirmed skip of [pkg] at [atMs]; returns false when the package is silenced (Keep off) or the write failed. */
    @Synchronized
    fun note(context: Context, pkg: String, atMs: Long): Boolean {
        val p = prefs(context)
        if (pkg in p.getStringSet(KEY_SILENCED, emptySet()).orEmpty()) return false
        val rows = decode(p.getStringSet(KEY_ROWS, emptySet()).orEmpty()).filter { it.pkg != pkg } + Row(pkg, atMs)
        return p.edit().putStringSet(KEY_ROWS, encode(rows)).commit()
    }

    /** The skip noted at [atMs] turned out wrong (a skip-watch reversal recorded the call): its row goes, unless newer. */
    @Synchronized
    fun retract(context: Context, pkg: String, atMs: Long): Boolean {
        val p = prefs(context)
        val rows = decode(p.getStringSet(KEY_ROWS, emptySet()).orEmpty())
        if (rows.none { it.pkg == pkg && it.lastSkipMs == atMs }) return true
        return p.edit().putStringSet(KEY_ROWS, encode(rows.filterNot { it.pkg == pkg && it.lastSkipMs == atMs })).commit()
    }

    /** The rows to show now: not expired, not silenced. */
    @Synchronized
    fun rows(context: Context, nowMs: Long): List<Row> {
        val p = prefs(context)
        val silenced = p.getStringSet(KEY_SILENCED, emptySet()).orEmpty()
        return decode(p.getStringSet(KEY_ROWS, emptySet()).orEmpty())
            .filter { it.pkg !in silenced && nowMs - it.lastSkipMs in 0..ROW_DAYS * DAY_MS }
            .sortedByDescending { it.lastSkipMs }
    }

    /** Keep off: the row goes and stays away for [pkg] until its switch is changed. */
    @Synchronized
    fun keepOff(context: Context, pkg: String): Boolean {
        val p = prefs(context)
        val rows = decode(p.getStringSet(KEY_ROWS, emptySet()).orEmpty()).filter { it.pkg != pkg }
        val silenced = p.getStringSet(KEY_SILENCED, emptySet()).orEmpty() + pkg
        return p.edit().putStringSet(KEY_ROWS, encode(rows)).putStringSet(KEY_SILENCED, silenced).commit()
    }

    /** The user changed [pkg]'s switch (Turn on here, or the app list): its row and its Keep off mark go. */
    @Synchronized
    fun onSwitchChanged(context: Context, pkg: String): Boolean {
        val p = prefs(context)
        val rows = decode(p.getStringSet(KEY_ROWS, emptySet()).orEmpty()).filter { it.pkg != pkg }
        val silenced = p.getStringSet(KEY_SILENCED, emptySet()).orEmpty() - pkg
        return p.edit().putStringSet(KEY_ROWS, encode(rows)).putStringSet(KEY_SILENCED, silenced).commit()
    }

    private fun encode(rows: List<Row>): Set<String> = rows.map { "${it.pkg}|${it.lastSkipMs}" }.toSet()

    private fun decode(raw: Set<String>): List<Row> = raw.mapNotNull { s ->
        val bar = s.lastIndexOf('|')
        val at = if (bar > 0) s.substring(bar + 1).toLongOrNull() else null
        if (at == null) null else Row(s.substring(0, bar), at)
    }
}
