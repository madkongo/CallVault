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
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingItem
import com.baba.callvault.data.recordings.RecordingsRepository.RecordingSource
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.transcripts.FavouriteRepository
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.system.storage.UnstarRisk.Verdict
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The only door for removing a star (BabApps #426): every unstar button goes through [toggle], which asks first when
 * the next clean-up would delete the recording ([UnstarRisk]). `UnstarGuardTest` fails if another file calls
 * [FavouriteRepository.remove] / `toggle` directly. Re-starring never asks.
 */
object UnstarGuard {

    private const val TAG = "CV:UnstarGuard"

    /** What the dialog needs: which recording, why we ask, and the scheduled clean-up time to name. */
    data class Ask(val displayName: String, val verdict: Verdict, val hour: Int, val minute: Int)

    /**
     * Stars [item], or unstars it. Returns null when it did what was asked, or an [Ask] when an unstar needs the
     * user's answer first (nothing has changed then; [confirmUnstar] applies it).
     */
    suspend fun toggle(context: Context, item: RecordingItem, currentlyStarred: Boolean): Ask? {
        if (!currentlyStarred) {
            FavouriteRepository.add(context, item.displayName)
            return null
        }
        val verdict = verdictFor(context, item)
        if (verdict == Verdict.SAFE) {
            FavouriteRepository.remove(context, item.displayName)
            return null
        }
        val prefs = AppPreferences(context)
        return Ask(item.displayName, verdict, prefs.getRetentionTimeHour(), prefs.getRetentionTimeMinute())
    }

    /** The user chose "Unstar" in the dialog. */
    suspend fun confirmUnstar(context: Context, displayName: String) {
        FavouriteRepository.remove(context, displayName)
    }

    /** Never throws: a failed read is [Verdict.UNKNOWN], so the user is asked rather than a recording put at risk. */
    private suspend fun verdictFor(context: Context, item: RecordingItem): Verdict = withContext(Dispatchers.IO) {
        try {
            val prefs = AppPreferences(context)
            val rules = UnstarRisk.Rules(
                localDays = prefs.getRetentionLocalDays(),
                driveDays = prefs.getRetentionDriveDays(),
                capBytes = prefs.getStorageCapBytes(),
                target = prefs.getStorageTarget(),
                template = prefs.getFileNameTemplate(),
                mergedNames = RecordingDatabase.get(context).mergePartDao().allMergedNames().toSet(),
            )
            if (rules.isOff) return@withContext Verdict.SAFE
            val catalogue = RecordingCatalog.allOrNull(context)
                ?: return@withContext unknown(context, item, "the catalog could not be read")
            val now = System.currentTimeMillis()
            val verdict = if (catalogue.any { it.displayName == item.displayName }) {
                val starred = FavouriteRepository.snapshot(context).toSet()
                UnstarRisk.forCatalogued(item.displayName, catalogue, starred, rules, now)
            } else {
                UnstarRisk.forUntracked(
                    item.displayName, item.startedAtMillis, item.lastModified,
                    onDevice = item.source != RecordingSource.DRIVE, onDrive = item.source != RecordingSource.LOCAL,
                    rules = rules, now = now,
                )
            }
            if (verdict == Verdict.UNKNOWN) unknown(context, item, "no date or no catalog row to judge by")
            verdict
        } catch (e: Exception) {
            unknown(context, item, "check failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun unknown(context: Context, item: RecordingItem, why: String): Verdict {
        AppLogger.w(TAG, "Unstar check unknown for '${item.displayName}' ($why); asking the user")
        // Always-on, so a report shows why the question appeared even with debug logging off (checklist item 7).
        UsbDebuggingEvents.record(context, "unstar: asked because the clean-up check was unknown ($why)")
        return Verdict.UNKNOWN
    }
}
