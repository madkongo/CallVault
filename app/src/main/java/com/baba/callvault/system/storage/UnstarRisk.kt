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
import com.baba.callvault.data.recordings.db.RecordingOrigin

/**
 * Whether removing a recording's star could let the next clean-up delete it (BabApps #426).
 *
 * Starred recordings are never deleted by age or by the size cap, so removing the star is the moment a recording
 * becomes deletable, silently, at the next nightly run. The UI asks first when this says so.
 *
 * **It reads settings and the call's date, never copy state.** Predicting which copy exists, is uploaded or is proven
 * means simulating sync, retention and the catalogue together, and kept missing cases (a Both-mode row with no Drive
 * copy yet is uploaded by the sync sweep and then deleted whole). So: ask when the call's age passes ANY active period
 * that applies to the storage target (the device period or the Drive period), or the cap
 * would pick it. Every active period is judged whatever the storage target: the sweep enforces the Drive period on Drive
 * copies, and the device period on device copies, in every mode (a user who moved from Drive to device-only mode can
 * still hold Drive-only rows). It may over-ask; it must never answer [Kind.SAFE] wrongly.
 *
 * **The date** is the OLDEST date known: the call start parsed from the file name and every row date above zero. A
 * copy's last-modified normally cannot be earlier than the call start, but clocks move back, FAT files carry 1980, and
 * a timezone parse can land late; the minimum is never later than what the sweep itself uses.
 *
 * **The window.** Not the tap, and not only the next run: age is judged [LOOKAHEAD_MS] (a week, which holds the 24 h
 * slack for WorkManager running late) after the next scheduled run, because a call two days short of the period would
 * otherwise be unstarred silently and deleted two days later. Asking early is the intended safe direction.
 *
 * **Size cap headroom.** One more call may land before the sweep, so the cap is lowered by the size of the largest
 * CallVault call in the catalogue (one call, not a day of calls; never below zero), judged by the same row test as
 * [isSweepable]. A file no rule could ever make CallVault's, and an import, are not calls CallVault records, so they are not headroom: a large one
 * made every unstar ask while the limit could never be reached (BabApps #599). The check runs on the full catalogue,
 * before the age pass, so it may ask about a recording the age pass would have removed first. Over-asking is intended.
 *
 * Built from the sweep's own helpers ([RetentionPolicy.cutoffFor], [RetentionPolicy.isExpired],
 * [RetentionPolicy.agesOut], [RetentionPolicy.isOursToSweep], [StorageCapPolicy]); no cut-off arithmetic is copied.
 */
object UnstarRisk {

    private const val DAY_MS = 24L * 60L * 60L * 1000L

    /** 2000-01-01 UTC: an earlier file date is a reset clock or a FAT epoch, not a call date. */
    private const val PLAUSIBLE_AFTER_MS = 946_684_800_000L

    /** How far past the next scheduled run the check looks: a week of clean-ups, which includes the 24 h slack. */
    const val LOOKAHEAD_MS = 7L * DAY_MS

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
        val ageDays: Long? = null,
        /** The storage target is device-only, so a device copy may be the only one. */
        val localMode: Boolean = false,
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

    /**
     * Whether the sweep could ever delete [displayName] automatically (not an import, and proven CallVault's, BabApps #157). With the
     * catalogue the sweep's own row test decides, so the verdict matches what the sweep does. A row that is missing, UNKNOWN, FOUND, DRIVE_SEEN or LEGACY may be
     * upgraded later (the own-publish drain), and then the sweep could delete it unwarned, so those, and an unreadable catalogue, are
     * answered by the name test: it over-asks, the safe direction (BabApps #157).
     */
    fun isSweepable(displayName: String, rules: Rules, catalogue: List<RecordingEntry>? = null): Boolean {
        if (!RetentionPolicy.agesOut(displayName)) return false
        val byName = { RetentionPolicy.mayBeSweptByNameOnly(displayName, rules.template, rules.mergedNames) }
        if (catalogue == null) return byName()
        val row = catalogue.firstOrNull { it.displayName == displayName } ?: return byName()
        // An UNKNOWN, FOUND, DRIVE_SEEN or LEGACY row can be upgraded later (an own writer's publish proves it, RecordingOrigin.merge), after which the sweep may delete it: ask now, by name (over-asking is safe).
        if (row.origin == RecordingOrigin.UNKNOWN || row.origin == RecordingOrigin.FOUND || row.origin == RecordingOrigin.DRIVE_SEEN || row.origin == RecordingOrigin.LEGACY) return byName()
        return RetentionPolicy.isOursToSweep(row, rules.mergedNames)
    }

    /**
     * @param startedAtMillis the call start parsed from the name, or null.
     * @param rowDates every date the row/list knows (0 or less = unknown); the oldest is used when there is no start.
     * @param catalogue the full catalogue for the cap, or null when it could not be read.
     * @param starred the starred names; other starred recordings keep protecting themselves from the cap.
     * @param sweepAt the next scheduled run ([RetentionScheduler.nextRunMillis]).
     * @param now the present, for the age the dialog shows.
     */
    fun judge(
        displayName: String, startedAtMillis: Long?, rowDates: List<Long>, catalogue: List<RecordingEntry>?,
        starred: Set<String>, rules: Rules, sweepAt: Long, now: Long,
    ): Verdict {
        val capPicked = catalogue != null && capPicks(displayName, catalogue, starred - displayName, rules)
        return judgeWithCap(displayName, startedAtMillis, rowDates, catalogue, capPicked, rules, sweepAt, now)
    }

    /** One call of a batch whose marks are being removed together (#690 D20). */
    data class Member(val displayName: String, val startedAtMillis: Long?, val rowDates: List<Long>)

    /**
     * [judge] for several calls that lose their LAST mark together (#690 D20): the age check per call exactly as [judge] does it, and
     * the size cap computed ONCE with every member unprotected ([marked] minus all of them), so two calls that only together pass the
     * cap are both asked about (T17). [marked] is every name the clean-up spares as marked (stars, tags, sidecar keeps).
     */
    fun judgeMany(
        members: List<Member>, catalogue: List<RecordingEntry>?, marked: Set<String>, rules: Rules, sweepAt: Long, now: Long,
    ): Map<String, Verdict> {
        if (members.isEmpty()) return emptyMap()
        val losing = members.mapTo(HashSet()) { it.displayName }
        val picked = if (catalogue != null) capPicksMany(losing, catalogue, marked - losing, rules) else emptySet()
        return members.associate { m ->
            m.displayName to judgeWithCap(m.displayName, m.startedAtMillis, m.rowDates, catalogue, m.displayName in picked, rules, sweepAt, now)
        }
    }

    private fun judgeWithCap(
        displayName: String, startedAtMillis: Long?, rowDates: List<Long>, catalogue: List<RecordingEntry>?,
        capPicked: Boolean, rules: Rules, sweepAt: Long, now: Long,
    ): Verdict {
        if (rules.isOff || !isSweepable(displayName, rules, catalogue)) return Verdict.SAFE
        val judgeAt = sweepAt + LOOKAHEAD_MS
        val date = (listOfNotNull(startedAtMillis) + rowDates).filter { it > 0L }.minOrNull()
        val deviceDays = rules.localDays.coerceAtLeast(0)
        val driveDays = rules.driveDays.coerceAtLeast(0)
        fun passes(days: Int) = days > 0 && date != null && RetentionPolicy.isExpired(date, RetentionPolicy.cutoffFor(days, judgeAt))
        val devicePassed = passes(deviceDays)
        val drivePassed = passes(driveDays)
        if (devicePassed || drivePassed || capPicked) {
            return Verdict(
                Kind.ASK,
                devicePeriodDays = if (devicePassed) deviceDays else 0,
                drivePeriodDays = if (drivePassed) driveDays else 0,
                capApplies = capPicked,
                ageDays = shownDate(startedAtMillis, rowDates, now)?.let { ((now - it) / DAY_MS).coerceAtLeast(0L) },
                localMode = rules.target == StorageTarget.LOCAL,
            )
        }
        val dateNeeded = (deviceDays > 0 || driveDays > 0) && date == null
        val capNeeded = rules.capBytes > 0L && catalogue == null
        return if (dateNeeded || capNeeded) Verdict.UNKNOWN else Verdict.SAFE
    }

    /**
     * The date the dialog shows an age from, always against NOW (the judging looks a week ahead, the age must not).
     * The parsed call start when there is one; otherwise the oldest row date that is plausible (after 2000, not in the
     * future), so a FAT 1980 date is judged but never shown as "16,800 days"; otherwise null (no age shown).
     */
    private fun shownDate(startedAtMillis: Long?, rowDates: List<Long>, now: Long): Long? =
        startedAtMillis?.takeIf { it > 0L } ?: rowDates.filter { it in PLAUSIBLE_AFTER_MS..now }.minOrNull()

    /**
     * The largest size among rows that are, or may yet prove to be, CallVault calls (the [isSweepable] row test, one row at a time): what
     * one more call could add before the sweep (BabApps #599). A row judged by name counts, the safe direction. Never below zero.
     *
     * Accepted narrow limit (#599 review A-4): a pending own call (UNKNOWN until the drain upgrades it) whose name fits only an OLDER
     * template is left out, as [isSweepable] leaves it out for the unstarred file itself. It needs a failed catalogue write and a
     * template change inside the drain's window; the headroom is one call's size, so at worst a question is not asked that once.
     */
    private fun ownCallHeadroom(catalogue: List<RecordingEntry>, rules: Rules): Long =
        (catalogue.filter { mayBeOwnCall(it, rules) }.maxOfOrNull { it.localSizeBytes ?: 0L } ?: 0L).coerceAtLeast(0L)

    private fun mayBeOwnCall(row: RecordingEntry, rules: Rules): Boolean = isSweepable(row.displayName, rules, listOf(row))

    /**
     * For the warning only, assume ownership and Drive proof can resolve for the target admitted by
     * [isSweepable]. Keep other rows unchanged and reserve room for one more call.
     */
    private fun capPicks(displayName: String, catalogue: List<RecordingEntry>, starredAfter: Set<String>, rules: Rules): Boolean =
        displayName in capPicksMany(setOf(displayName), catalogue, starredAfter, rules)

    /** Which of [subjects] the cap would pick, with [subjects] all unprotected at once and every other row as it is (#690 T17). */
    private fun capPicksMany(subjects: Set<String>, catalogue: List<RecordingEntry>, starredAfter: Set<String>, rules: Rules): Set<String> {
        if (rules.capBytes <= 0L) return emptySet()
        val headroom = ownCallHeadroom(catalogue, rules)
        val candidates = catalogue.mapNotNull {
            StorageCapPolicy.candidateFor(it, it.displayName in starredAfter, rules.target, rules.mergedNames)
                ?.let { c -> if (it.displayName in subjects) c.copy(isOnlyCopy = false, isForeign = false) else c }
        }
        return StorageCapPolicy.selectForEviction(candidates, (rules.capBytes - headroom).coerceAtLeast(1L)).filterTo(HashSet()) { it in subjects }
    }
}
