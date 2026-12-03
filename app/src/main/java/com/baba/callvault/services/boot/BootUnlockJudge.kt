/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import android.content.Context
import android.provider.CallLog
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.health.CallLogEntry
import com.baba.callvault.data.recordings.RecordingDirection
import com.baba.callvault.data.recordings.RecordingMetadata
import com.baba.callvault.data.settings.DistributionFreeze
import com.baba.callvault.services.call.AutoRecord
import com.baba.callvault.services.call.AutoRecordRules
import com.baba.callvault.services.call.NumberEvidence
import com.baba.callvault.services.call.RuleDoubt
import com.baba.callvault.system.storage.MinDurationPolicy
import com.baba.callvault.utils.PhoneNumberManager
import com.baba.callvault.utils.runCatchingSuspend

/** What the user's own rules say about one call from before the first unlock. */
internal sealed interface CallVerdict {
    /**
     * No rule skips it: CallVault would have recorded it, so it counts as "not recorded". [doubts] says what could not be checked while the live
     * path's "when in doubt, record" let it through (a permission missing, an unsure match, a call at the edge of the minimum length): the live
     * path records such a call, so it counts, and the doubt is said in the always-on log.
     */
    data class Counted(val doubts: List<RuleDoubt> = emptyList()) : CallVerdict

    /** A rule of the user's keeps it from being recorded ([rule] is the rule's word): it is left out of the count and marked as seen, as the live path does. */
    data class SkippedByRule(val rule: String) : CallVerdict

    /** Judging the call threw: nothing is claimed either way. [cause] is the failure behind [RuleDoubt.JUDGE_FAILED]. */
    data class Unknown(val why: RuleDoubt, val cause: Throwable? = null) : CallVerdict
}

/**
 * N2-019 r2 HIGH-1: judges each call of the pre-unlock window by the rules the recorder itself applies, through [AutoRecordRules] (the very
 * function the live call path asks) and [MinDurationPolicy] (the very function both capture paths use). The process was not running before the
 * unlock, so nothing marked the calls a rule skipped (the live path's `noteSkippedCallSeen`); this count is the only judge, and a call is never
 * told as "not recorded" when the user's own rule would have skipped it. A rule that cannot be checked is [CallVerdict.Unknown]: never guessed.
 */
internal open class BootUnlockJudge(private val context: Context, private val preferences: AppPreferences) {
    private val rules = AutoRecordRules(
        context, preferences, lookupTimeoutMs = CONTACTS_LOOKUP_TIMEOUT_MS,
        onLookupStall = { ms -> BootUnlockGap.say(context.applicationContext, com.baba.callvault.utils.safelog.SafeLine.of(com.baba.callvault.utils.safelog.templates.WdLines.BG_LOOKUP_NOT_CANCELLED, com.baba.callvault.utils.safelog.Arg.count(ms.toInt()))) },
    )
    private val minSeconds: Int = preferences.getMinDurationSeconds()
    private val frozen: Boolean = DistributionFreeze.active(preferences)

    /** Never throws (a cancellation excepted). Reads the contacts provider in the mode that ignores saved contacts: off the main thread. */
    open suspend fun judge(call: CallLogEntry): CallVerdict = runCatchingSuspend { judgeChecked(call) }
        .getOrElse { CallVerdict.Unknown(RuleDoubt.JUDGE_FAILED, it) }

    private suspend fun judgeChecked(call: CallLogEntry): CallVerdict {
        // The minimum length: the recording of a shorter call is discarded when it is finished (both capture paths, [MinDurationPolicy]).
        if (MinDurationPolicy.shouldDiscard(call.durationSeconds * MS_PER_SECOND, minSeconds, frozen)) return CallVerdict.SkippedByRule(RULE_MIN_LENGTH)
        val evidence = evidenceOf(call)
        val metadata = RecordingMetadata.enrichMetadata(
            context,
            RecordingMetadata(
                // A number the phone withheld is no number, whatever an OEM row holds (as the live path's resolved number).
                rawPhoneNumber = (evidence as? NumberEvidence.Known)?.number,
                direction = if (call.isIncoming) RecordingDirection.INCOMING else RecordingDirection.OUTGOING,
            ),
        )
        val answer: AutoRecord = rules.evaluate(metadata, evidence)
        if (!answer.record) return CallVerdict.SkippedByRule(answer.ruleSkip ?: RULE_AUTO_RECORD_OFF)
        // The live path would have recorded it. A call this close to the minimum may still have been discarded by the recording's own length: it
        // met the user's minimum and no recording exists, so it counts, and the edge is said.
        val nearLimit = if (isNearMinimum(call)) listOf(RuleDoubt.LENGTH_NEAR_LIMIT) else emptyList()
        return CallVerdict.Counted(answer.doubts + nearLimit)
    }

    private fun isNearMinimum(call: CallLogEntry): Boolean =
        !frozen && minSeconds > 0 && call.durationSeconds < minSeconds + START_LAG_SECONDS

    /**
     * What the log says about the other party's number, in the live path's own terms ([NumberEvidence.of]): a presentation the phone did not
     * allow (restricted, unknown, payphone) is withheld whatever the row holds, an OEM token ("Private", "anonymous", "+") is withheld, a number
     * is read, and a blank number under an allowed presentation is not read.
     */
    private fun evidenceOf(call: CallLogEntry): NumberEvidence {
        val shown = call.presentation != CallLog.Calls.PRESENTATION_RESTRICTED &&
            call.presentation != CallLog.Calls.PRESENTATION_UNKNOWN &&
            call.presentation != CallLog.Calls.PRESENTATION_PAYPHONE
        val raw = call.number
        return when {
            !shown -> NumberEvidence.Withheld
            raw.isNullOrBlank() -> NumberEvidence.Unknown(NumberEvidence.Why.NOT_PROVEN)
            PhoneNumberManager.sanitizeOemNumber(raw) == null -> NumberEvidence.Withheld
            else -> NumberEvidence.Known(raw)
        }
    }

    companion object {
        /** The bound of one saved-contact lookup of the count. The live call decision has none. */
        const val CONTACTS_LOOKUP_TIMEOUT_MS = 2_000L

        /** Word of the minimum-length rule in the always-on count (the other rules keep the words of [AutoRecord]). */
        const val RULE_MIN_LENGTH = "minimum-length"

        /** A direction whose auto-record switch is off; [ExpectState][com.baba.callvault.data.health.ExpectState] already filters these, so this is a safety net. */
        const val RULE_AUTO_RECORD_OFF = "auto-record-off"

        /** How long after the answer a recording can start (its spin-up), so its length is shorter than the call log's by up to this. */
        const val START_LAG_SECONDS = 5L

        private const val MS_PER_SECOND = 1_000L
    }
}
