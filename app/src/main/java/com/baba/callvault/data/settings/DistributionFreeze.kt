/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import android.content.Context
import com.baba.callvault.data.AppPreferences

/**
 * ONE app-wide freeze while a filter cannot be read, or a window that had one has not been reviewed (G09-A F2, design 3.5 r5).
 * While it is active the app records as normal but does not distribute (Drive copy, transcription, summaries, share-out) and
 * does not delete on its own (retention, size cap, unanswered 24 h, too-short). The call path only READS [active] once at
 * finalize; nothing on the call path writes the window.
 *
 * The window lives in the main preferences file next to the filter keys, so the commit that changes a filter also changes it.
 * Fail closed: any value of the wrong type, or a read that throws, means frozen.
 */
object DistributionFreeze {

    const val SINCE = "freeze_since"
    const val UNTIL = "freeze_until"
    const val UNITS = "freeze_units"
    const val REVIEWED = "freeze_reviewed"
    const val CATCHUP = "freeze_catchup"

    const val UNIT_CONTACT_IN = "contact_in"
    const val UNIT_CONTACT_OUT = "contact_out"
    const val UNIT_APP = "app"

    val WINDOW_KEYS: Set<String> = setOf(SINCE, UNTIL, UNITS, REVIEWED, CATCHUP)

    /** The units that read Unknown now. */
    fun unknownUnits(raw: Map<String, *>): Set<String> = buildSet {
        if (ContactFilterRead.read(raw, true) == FilterRead.Unknown) add(UNIT_CONTACT_IN)
        if (ContactFilterRead.read(raw, false) == FilterRead.Unknown) add(UNIT_CONTACT_OUT)
        if (AppFilterRead.read(raw) == FilterRead.Unknown) add(UNIT_APP)
    }

    /** True when a filter is unknown, or a window exists that has not been reviewed, or the window itself cannot be read. */
    fun active(raw: Map<String, *>): Boolean {
        if (unknownUnits(raw).isNotEmpty()) return true
        if (raw.containsKey(REVIEWED) && raw[REVIEWED] !is Boolean) return true
        if (raw.containsKey(CATCHUP) && raw[CATCHUP] !is Boolean) return true
        if (raw.containsKey(UNTIL) && raw[UNTIL] !is Long) return true
        if (raw.containsKey(UNITS) && raw[UNITS] !is String) return true
        if (!raw.containsKey(SINCE)) return false
        if (raw[SINCE] !is Long) return true
        return raw[REVIEWED] != true
    }

    /** The question for every consumer. Never throws: a failed read is frozen. */
    fun active(preferences: AppPreferences): Boolean = runCatching { active(preferences.rawValues()) }.getOrDefault(true)

    fun active(context: Context): Boolean = active(AppPreferences(context))

    /** A window whose own keys cannot be read: shown by the card with its own row so the user can always lift it. */
    fun isCorrupt(raw: Map<String, *>): Boolean =
        (raw.containsKey(SINCE) && raw[SINCE] !is Long) || (raw.containsKey(UNTIL) && raw[UNTIL] !is Long) ||
            (raw.containsKey(REVIEWED) && raw[REVIEWED] !is Boolean) || (raw.containsKey(CATCHUP) && raw[CATCHUP] !is Boolean) ||
            (raw.containsKey(UNITS) && raw[UNITS] !is String)

    /**
     * The window keys to write in the SAME commit as [writes] (null = remove the key). A filter that is unknown after the write
     * keeps or opens the window; every filter known again closes it with `until`. A window never written (2.5.1 data carried
     * over an upgrade) is opened at [lastUpdateMs] so it still needs a review (a missing window is never "ended, no review").
     */
    fun windowAfter(before: Map<String, *>, writes: Map<String, Any?>, nowMs: Long, lastUpdateMs: Long): Map<String, Any?> {
        val after = before.toMutableMap<String, Any?>().apply { for ((k, v) in writes) if (v == null) remove(k) else put(k, v) }
        val unknownBefore = unknownUnits(before)
        val unknownAfter = unknownUnits(after)
        val since = before[SINCE] as? Long
        val open = since != null && before[UNTIL] == null && before[REVIEWED] != true
        val out = LinkedHashMap<String, Any?>()
        if (unknownAfter.isNotEmpty()) {
            val closedAndReviewed = since != null && before[REVIEWED] == true
            out[SINCE] = if (closedAndReviewed || since == null) nowMs else since
            out[UNTIL] = null
            if (closedAndReviewed) { out[REVIEWED] = null; out[CATCHUP] = null }
            val seen = (before[UNITS] as? String).orEmpty().split(',').filter { it.isNotEmpty() }.toSet()
            out[UNITS] = (seen + unknownAfter).sorted().joinToString(",")
        } else if (unknownBefore.isNotEmpty() || open) {
            if (since == null) out[SINCE] = lastUpdateMs
            if (before[UNTIL] == null || unknownBefore.isNotEmpty()) out[UNTIL] = nowMs
            if (unknownBefore.isNotEmpty()) {
                val seen = (before[UNITS] as? String).orEmpty().split(',').filter { it.isNotEmpty() }.toSet()
                out[UNITS] = (seen + unknownBefore).sorted().joinToString(",")
            }
        }
        return out
    }

    /** The card answered the window ("Keep all", "Done", "Record everyone", or the corrupt row's resume): judged, catch-up owed. */
    fun reviewedWindow(nowMs: Long): Map<String, Any?> = mapOf(UNTIL to nowMs, REVIEWED to true, CATCHUP to true)

    /** The lift finished its hand-offs: the window keys go in one commit. */
    fun clearedWindow(): Map<String, Any?> = WINDOW_KEYS.associateWith { null }

    fun catchupOwed(raw: Map<String, *>): Boolean = raw[CATCHUP] == true && raw[REVIEWED] == true
}
