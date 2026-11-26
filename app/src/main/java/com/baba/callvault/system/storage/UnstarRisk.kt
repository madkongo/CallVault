/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.RecordingEntry

/**
 * Whether removing a recording's star could let the next clean-up delete it (BabApps #426).
 *
 * Starred recordings are never deleted by age or by the size cap, so removing the star is the moment a recording
 * becomes deletable, silently, at the next nightly run. The UI asks first when this says so.
 *
 * **It reads settings and the call's date, never copy state.** Predicting which copy exists, is uploaded or is proven
 * means simulating sync, retention and the catalogue together, and kept missing cases (a Both-mode row with no Drive
 * copy yet is uploaded by the sync sweep and then deleted whole). So: ask when the call's age passes ANY active period
 * that applies to the storage target (LOCAL: the device period; DRIVE: the Drive period; BOTH: either), or the cap
 * would pick it. It may over-ask; it must never answer [Kind.SAFE] wrongly.
 *
 * **The date** is a lower bound every copy shares: the call start parsed from the file name, else the oldest date the
 * row knows. A copy's last-modified cannot be earlier than the call start, so judging by it is never later than the
 * sweep's own judgement.
 *
 * **When it judges.** Not at the tap: age is judged at the next scheduled run plus [SWEEP_SLACK_MS] (WorkManager may
 * run later than its anchor). Asking a day early is the intended safe direction.
 *
 * **Size cap headroom.** One more call may land before the sweep, so the cap is lowered by the size of the largest
 * recording in the catalogue (one call, not a day of calls). The check runs on the full catalogue, before the age
 * pass, so it may ask about a recording the age pass would have removed first. Over-asking is intended.
 *
 * Built from the sweep's own helpers ([RetentionPolicy.cutoffFor], [RetentionPolicy.isExpired],
 * [RetentionPolicy.agesOut], [RetentionPolicy.isOursToSweep], [StorageCapPolicy]); no cut-off arithmetic is copied.
 */
object UnstarRisk {

    /** Slack after the scheduled run: WorkManager may run the periodic job later than its anchor. */
    const val SWEEP_SLACK_MS = 24L * 60L * 60L * 1000L
    private const val DAY_MS = 24L * 60L * 60L * 1000L

    enum class Kind {
        /** The next clean-up cannot delete it: unstar at once. */
        SAFE,
        /** It could not be established (no date, unreadable catalogue, failed read): ask, failing safe toward keeping. */
        UNKNOWN,
        /** The next clean-up could delete it: ask first. */
        ASK,
    }

    /**
     * The answer, with what applies for the wording: the device and Drive periods the call's age passes (0 = not
     * passed), whether the cap would pick it, and the call's age in days at the sweep.
     */
    data class Verdict(
        val kind: Kind,
        val devicePeriodDays: Int = 0,
        val drivePeriodDays: Int = 0,
        val capApplies: Boolean = false,
        val ageDays: Long = 0L,
    ) {
        companion object {
            val SAFE = Verdict(Kind.SAFE)
            val UNKNOWN = Verdict(Kind.UNKNOWN)
        }
    }

    /** The clean-up settings the sweep reads, as plain values. */
    data class Rules(
        val localDays: Int,
        val driveDays: Int,
        val capBytes: Long,
        val target: StorageTarget,
        val template: String,
        val mergedNames: Set<String>,
    ) {
        val isOff: Boolean get() = localDays <= 0 && driveDays <= 0 && capBytes <= 0L
    }

    /** Whether the sweep could ever delete [displayName] automatically (not an import, and a name CallVault wrote). */
    fun isSweepable(displayName: String, rules: Rules): Boolean =
        RetentionPolicy.agesOut(displayName) && RetentionPolicy.isOursToSweep(displayName, rules.template, rules.mergedNames)

    /**
     * @param startedAtMillis the call start parsed from the name, or null.
     * @param rowDates every date the row/list knows (0 or less = unknown); the oldest is used when there is no start.
     * @param catalogue the full catalogue for the cap, or null when it could not be read.
     * @param starred the starred names; other starred recordings keep protecting themselves from the cap.
     * @param sweepAt the next scheduled run ([RetentionScheduler.nextRunMillis]).
     */
    fun judge(
        displayName: String, startedAtMillis: Long?, rowDates: List<Long>, catalogue: List<RecordingEntry>?,
        starred: Set<String>, rules: Rules, sweepAt: Long,
    ): Verdict {
        if (rules.isOff || !isSweepable(displayName, rules)) return Verdict.SAFE
        val judgeAt = sweepAt + SWEEP_SLACK_MS
        val date = startedAtMillis?.takeIf { it > 0L } ?: rowDates.filter { it > 0L }.minOrNull()
        val deviceDays = if (rules.target == StorageTarget.DRIVE) 0 else rules.localDays.coerceAtLeast(0)
        val driveDays = if (rules.target == StorageTarget.LOCAL) 0 else rules.driveDays.coerceAtLeast(0)
        fun passes(days: Int) = days > 0 && date != null && RetentionPolicy.isExpired(date, RetentionPolicy.cutoffFor(days, judgeAt))
        val devicePassed = passes(deviceDays)
        val drivePassed = passes(driveDays)
        val capPicked = catalogue != null && capPicks(displayName, catalogue, starred - displayName, rules)
        if (devicePassed || drivePassed || capPicked) {
            return Verdict(
                Kind.ASK,
                devicePeriodDays = if (devicePassed) deviceDays else 0,
                drivePeriodDays = if (drivePassed) driveDays else 0,
                capApplies = capPicked,
                ageDays = date?.let { ((sweepAt - it) / DAY_MS).coerceAtLeast(0L) } ?: 0L,
            )
        }
        val dateNeeded = (deviceDays > 0 || driveDays > 0) && date == null
        val capNeeded = rules.capBytes > 0L && catalogue == null
        return if (dateNeeded || capNeeded) Verdict.UNKNOWN else Verdict.SAFE
    }

    /**
     * Whether the cap would pick [displayName] once unstarred. Its "Drive copy not proven" flag is cleared (copy state is
     * not predicted), and the cap is lowered by the largest recording as headroom for one more call.
     */
    private fun capPicks(displayName: String, catalogue: List<RecordingEntry>, starredAfter: Set<String>, rules: Rules): Boolean {
        if (rules.capBytes <= 0L) return false
        val headroom = catalogue.maxOfOrNull { it.localSizeBytes ?: 0L } ?: 0L
        val candidates = catalogue.mapNotNull {
            StorageCapPolicy.candidateFor(it, it.displayName in starredAfter, rules.target, rules.template, rules.mergedNames)
                ?.let { c -> if (it.displayName == displayName) c.copy(isOnlyCopy = false) else c }
        }
        return displayName in StorageCapPolicy.selectForEviction(candidates, (rules.capBytes - headroom).coerceAtLeast(1L))
    }
}
