/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.SupersededOriginals
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.trash.TrashedKeys
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.runCatchingSuspend
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RescueLines

/**
 * How many catalogued files, and how many phone bytes, retention leaves alone for want of proof that CallVault wrote them (BabApps #157):
 * what the storage line tells the user. Display only, never a proof source and never a delete gate.
 *
 * The count uses [isCounted], the test that says the sweep leaves the row alone and it is neither an import nor the drain's UNKNOWN.
 */
object UnprovenCount {
    private const val TAG = "CV:UnprovenCount"

    /** The origins that prove nothing about who wrote the file. UNKNOWN is the drain's, IMPORTED is the user's own import. */
    private val COUNTED = setOf(RecordingOrigin.FOUND, RecordingOrigin.DRIVE_SEEN, RecordingOrigin.LEGACY)

    /** Whether the count includes [entry]: the sweep leaves it alone for want of proof. */
    internal fun isCounted(entry: RecordingEntry, mergedNames: Set<String>): Boolean =
        entry.origin in COUNTED && RetentionPolicy.agesOut(entry.displayName) && !RetentionPolicy.isOursToSweep(entry, mergedNames)

    /** What the sweep leaves alone among [rows]: the same test the storage line's count uses. */
    internal fun leftAlone(rows: List<RecordingEntry>, mergedNames: Set<String>, excluded: Set<String> = emptySet()): List<RecordingEntry> =
        rows.filter { it.displayName !in excluded && isCounted(it, mergedNames) }

    /** Phone bytes only: a Drive-only row adds none. */
    internal fun phoneBytes(rows: List<RecordingEntry>): Long = rows.sumOf { it.localSizeBytes ?: 0L }

    private fun AppPreferences.cleanUpIsOff() = getRetentionLocalDays() <= 0 && getRetentionDriveDays() <= 0 && getStorageCapBytes() <= 0L

    /** Whether retention and the size cap are both off: no sweep runs, so nothing refreshes the count. */
    fun cleanUpIsOff(context: Context): Boolean = AppPreferences(context).cleanUpIsOff()

    /**
     * After a clean-up setting is saved (BabApps #599): when it switched retention and the cap between all-off and on ([wasOff] is the
     * state before the save), the count is written now: zero on the way off, the catalogue's count on the way on. No sweep runs while
     * everything is off, so without this, turning it back on showed the count from before it was turned off until the next nightly run.
     * A period or limit change that stays on refreshes nothing. Returns whether the count was refreshed.
     */
    suspend fun refreshIfSwitched(context: Context, wasOff: Boolean): Boolean {
        if (cleanUpIsOff(context) == wasOff) return false
        recordCurrent(context)
        return true
    }

    /**
     * Writes the storage line's count and phone bytes from the catalogue as it is now (catalogue without superseded originals, trashed names
     * left out, as the sweep reads it); zero while retention and the cap are both off, as the sweep writes it. Called by the sweep at the end of
     * a run that looked at everything. A read that fails writes nothing: the last count stays.
     */
    suspend fun recordCurrent(context: Context) {
        runCatchingSuspend {
            if (AppPreferences(context).cleanUpIsOff()) return@runCatchingSuspend UnprovenKept.record(context, 0, 0L)
            val merged = RecordingCatalog.mergedNamesOrNull(context) ?: return@runCatchingSuspend notRefreshed(context, NotRefreshed.MERGED_NAMES_UNREADABLE)
            val rows = RecordingCatalog.allOrNull(context)
                ?.let { SupersededOriginals.withoutOrNull(context, it) { e -> e.displayName } }
                ?: return@runCatchingSuspend notRefreshed(context, NotRefreshed.CATALOGUE_UNREADABLE)
            val trash = TrashedKeys.snapshotOrNull(context) ?: return@runCatchingSuspend notRefreshed(context, NotRefreshed.TRASH_UNREADABLE)
            val left = leftAlone(rows, merged, excluded = trash.names)
            UnprovenKept.record(context, left.size, phoneBytes(left))
        }.onFailure {
            AppLogger.w(TAG, "The unproven count could not be refreshed: ${it.javaClass.simpleName}")
            runCatchingSuspend { CallEndLog.record(context, SafeLine.of(RescueLines.RETENTION_UNPROVEN_COUNT_REFRESH_FAILED, Arg.failure(it))) }
        }
    }

    /** Why the stored count was left as it was (always-on line, a code only). */
    internal enum class NotRefreshed { MERGED_NAMES_UNREADABLE, CATALOGUE_UNREADABLE, TRASH_UNREADABLE }

    private suspend fun notRefreshed(context: Context, why: NotRefreshed) {
        AppLogger.w(TAG, "The unproven count was not refreshed: $why")
        runCatchingSuspend { CallEndLog.record(context, SafeLine.of(RescueLines.RETENTION_UNPROVEN_COUNT_NOT_REFRESHED, Arg.code(why))) }
    }
}
