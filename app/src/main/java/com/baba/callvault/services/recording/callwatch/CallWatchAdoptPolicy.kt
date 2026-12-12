/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callwatch

/**
 * What adoption does with one ENDED watch recording (design 2026-12-10 §5.7 steps 3–5), as a pure decision: judged before anything is
 * published. [Judged] is the app's own rules applied to the call-log row (BootUnlockJudge, the unlock count's judge).
 */
object CallWatchAdoptPolicy {
    enum class Result { PUBLISH, DELETE, HOLD }
    enum class Why { KEPT, NO_RULE, APP_SKIP, RULE, NO_PERMISSION, NO_ROW, NO_NUMBER, JUDGE_FAILED, NOT_FOUND, RECORDING_OFF }

    sealed interface Judged {
        object Kept : Judged
        object Excluded : Judged
        data class Cannot(val why: Why) : Judged
    }

    data class Decision(val result: Result, val why: Why)

    /**
     * The user's settings at adoption (review C1; D6: an adopted call follows the settings at adoption). The recorder's armed policy can be
     * stale (a write it never got), so master / phone-call recording and the number rules are read again here, before anything is published.
     */
    data class Now(val recordingOn: Boolean, val numberRuleIncoming: Boolean, val numberRuleOutgoing: Boolean)

    /** `v=1;k=v;...` → the map; null for anything else (another version, or no id). */
    fun parseFacts(line: String?): Map<String, String>? {
        val parts = line?.trim()?.split(';') ?: return null
        if (parts.firstOrNull() != "v=1") return null
        val map = parts.drop(1).mapNotNull { p -> p.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
        return map.takeIf { it["id"] != null }
    }

    fun decide(facts: Map<String, String>, judged: Judged, now: Now): Decision {
        if (facts["discard"] == "1" || facts["decision"] == "SKIP") return Decision(Result.DELETE, Why.APP_SKIP)
        // Recording (master) or phone-call recording is off now: never published. Held, not deleted: the user's switch is no delete action,
        // and a call recorded while it was on is not lost; it stays counted in the waiting notice until it can be published.
        if (!now.recordingOn) return Decision(Result.HOLD, Why.RECORDING_OFF)
        val ruleNow = when (facts["dir"]) { "in" -> now.numberRuleIncoming; "out" -> now.numberRuleOutgoing; else -> now.numberRuleIncoming || now.numberRuleOutgoing }
        val numberRule = ruleNow || facts["flags"].orEmpty().split(',').contains("rules_pending")
        return when (judged) {
            Judged.Kept -> Decision(Result.PUBLISH, Why.KEPT)
            Judged.Excluded -> Decision(Result.DELETE, Why.RULE)
            // Cannot judge: with a number rule on the call is held, never published, until it can be judged or the user decides (r2 M5).
            is Judged.Cannot -> if (numberRule) Decision(Result.HOLD, judged.why) else Decision(Result.PUBLISH, Why.NO_RULE)
        }
    }
}
