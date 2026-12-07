/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.system.health

/**
 * The rules for the one background notice about things that can stop calls being recorded (R5). Pure, so each rule
 * is tested without a phone. The Android side is [RecordingRiskNotice].
 *
 * - A check runs once a day on the keep-alive tick, and at boot.
 * - The notice is posted only when the set of reasons differs from the set last posted, and at most once a day.
 *   A set the user already saw is never posted again, even if they swiped it away.
 * - It is cancelled as soon as no reason holds, or when recording is switched off by the user.
 */
object RecordingRiskNoticePolicy {

    const val DAY_MS = 24L * 60 * 60 * 1000

    /**
     * What was last done: when it last checked, when it last posted, and the set it posted. [lastJudgedUrgent] is the urgent part of the
     * reading the last decision saw (G08-A2, N2): every decision writes it, so a reading that was judged is not "changed" on the next tick,
     * and an urgent reason that appears is judged at once instead of at the next daily check.
     */
    data class State(
        val lastCheckAt: Long = 0L,
        val lastPostedAt: Long = 0L,
        val lastPostedSet: Set<RiskReason> = emptySet(),
        val lastJudgedUrgent: Set<RiskReason> = emptySet(),
    )

    sealed interface Decision {
        /** Post, or [updating] the notice that is already up, with these reasons. */
        /**
         * [shrinkOnly]: the set only lost reasons (row 158); the once-a-day wait is not restarted, so a reason that joins later is told
         * a day after the last time the user was told something new, not a day after a silent shrink.
         */
        data class Post(val reasons: List<RiskReason>, val updating: Boolean, val shrinkOnly: Boolean = false) : Decision
        data class Cancel(val why: String) : Decision
        /** [adoptSet] is a set that becomes the posted set without a post (an urgent reason went away and no notice is showing to update). */
        data class Skip(val why: String, val moveCheck: Boolean = true, val adoptSet: Set<RiskReason>? = null) : Decision
    }

    /**
     * The urgent part of what a reading saw: the urgent reasons that hold, empty when none does or when recording is switched off, and null
     * when an urgent reason could not be read (an unreadable part is never judged).
     */
    fun urgentNow(reasons: List<RiskReason>, unknown: Set<RiskReason>, recordingOff: Boolean): Set<RiskReason>? = when {
        recordingOff -> emptySet()
        unknown.any { it.urgent } -> null
        else -> reasons.filter { it.urgent }.toSet()
    }

    /**
     * Whether a periodic check may run: the first ever, one a day on, after the clock went back, at boot, or when the urgent part of the
     * phone differs from what was last judged ([urgentNow] null means it is not known, so the time rule alone applies).
     */
    fun isCheckDue(state: State, now: Long, atBoot: Boolean, urgentNow: Set<RiskReason>? = null): Boolean {
        if (atBoot || state.lastCheckAt == 0L) return true
        if (urgentNow != null && urgentNow != state.lastJudgedUrgent) return true
        val elapsed = now - state.lastCheckAt
        return elapsed < 0 || elapsed >= DAY_MS
    }

    /**
     * [reasons] are the notice-eligible ones that hold, in priority order; [unknown] the notice-eligible ones whose read
     * failed. An unknown reason that is in the posted set keeps the notice (it is carried into the effective set); an unknown
     * is never a reason to cancel, and a skip caused by one leaves `lastCheckAt` alone, so the next tick reads again (G12-A3).
     */
    fun decide(
        state: State,
        now: Long,
        reasons: List<RiskReason>,
        unknown: Set<RiskReason>,
        recordingOff: Boolean,
        /** Whether the notice is on screen now (null: unreadable). Asked only when an urgent reason went away. */
        noticeShowing: () -> Boolean? = { null },
    ): Decision {
        if (recordingOff) return Decision.Cancel("recording is switched off by the user")
        val carried = state.lastPostedSet intersect unknown
        val effective = RiskReason.values().filter { it in reasons || it in carried }
        if (effective.isEmpty()) {
            // Every posted reason was positively read as gone (an unknown that was never posted cannot keep them).
            if (state.lastPostedSet.isNotEmpty() || unknown.isEmpty()) return Decision.Cancel("no reason holds")
            return Decision.Skip("readings unknown", moveCheck = false)
        }
        // A skip that rests on an unknown never moves lastCheckAt, so the next (backed-off) read looks again.
        val keepCheck = carried.isNotEmpty()
        // An urgent reason that was not in the posted set is told now: the day gate is skipped (design W3-G08 T2).
        if (effective.any { it.urgent && it !in state.lastPostedSet }) return Decision.Post(effective, updating = state.lastPostedSet.isNotEmpty())
        if (effective.toSet() == state.lastPostedSet) {
            val why = if (reasons.isEmpty()) "readings unknown; notice kept" else "same reasons as the notice already posted"
            return Decision.Skip(why, moveCheck = !keepCheck)
        }
        // An urgent reason went away but others stay: update the notice that is up; with none up, only take the new set (never post a notice nobody asked for).
        if (state.lastPostedSet.any { it.urgent && it !in effective }) {
            return if (noticeShowing() == true) {
                Decision.Post(effective, updating = true)
            } else {
                Decision.Skip("an urgent reason is gone and no notice is showing", moveCheck = !keepCheck, adoptSet = effective.toSet())
            }
        }
        // Row 158 (#528): a reason the card dropped also leaves a notice that is on screen at once when nothing new joins (a smaller set is
        // never news, so it needs no day gate). A new reason alongside, or a notice not known to be up, keeps the day gate below.
        val onlyShrunk = effective.all { it in state.lastPostedSet }
        if (onlyShrunk && noticeShowing() == true) return Decision.Post(effective, updating = true, shrinkOnly = true)
        val sincePost = now - state.lastPostedAt
        if (state.lastPostedAt != 0L && sincePost in 0 until DAY_MS) return Decision.Skip("a notice was posted less than a day ago", moveCheck = !keepCheck)
        return Decision.Post(effective, updating = state.lastPostedSet.isNotEmpty())
    }

    /**
     * The state after [decision]. [urgentNow] is what the decision saw ([urgentNow] function); null (unreadable) leaves the last judged part,
     * so the next tick does not treat an unknown as a change.
     */
    fun nextState(state: State, decision: Decision, now: Long, urgentNow: Set<RiskReason>? = null): State {
        val judged = urgentNow ?: state.lastJudgedUrgent
        return when (decision) {
            is Decision.Post -> State(lastCheckAt = now, lastPostedAt = if (decision.shrinkOnly) state.lastPostedAt else now, lastPostedSet = decision.reasons.toSet(), lastJudgedUrgent = judged)
            is Decision.Cancel -> state.copy(lastCheckAt = now, lastPostedSet = emptySet(), lastJudgedUrgent = judged)
            is Decision.Skip -> {
                val adopted = decision.adoptSet?.let { state.copy(lastPostedSet = it) } ?: state
                (if (decision.moveCheck) adopted.copy(lastCheckAt = now) else adopted).copy(lastJudgedUrgent = judged)
            }
        }
    }

    /** The notice's text: the reason itself when there is one, a bullet list when there are several. */
    fun noticeText(labels: List<String>): String =
        if (labels.size == 1) labels.first() else labels.joinToString("\n") { "• $it" }

    fun formatSet(set: Set<RiskReason>): String = set.joinToString(",") { it.name }

    /** Reads a stored set; a name this version does not know is dropped rather than failing. */
    fun parseSet(stored: String?): Set<RiskReason> =
        stored.orEmpty().split(',').mapNotNull { name -> RiskReason.values().firstOrNull { it.name == name } }.toSet()
}
