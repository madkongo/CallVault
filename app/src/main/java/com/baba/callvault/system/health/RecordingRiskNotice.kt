/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.system.health

import android.content.Context
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.system.LocalizedContext
import com.baba.callvault.utils.AppLogger

/**
 * Posts, updates and cancels the one "Calls may not be recorded" notice (R5), following
 * [RecordingRiskNoticePolicy]. Never changes a setting. Every outcome that did something and every failure goes to the always-on log (once per change; "not due", and an idle Home with nothing unknown, are silent; class and constant names only);
 * a failure never reaches the caller, which is the keep-alive tick and the boot receiver.
 */
object RecordingRiskNotice {

    private const val TAG = "CV:RiskCheck"

    /** After a check that could not read a posted reason, the next tick waits this long before reading again. */
    const val RETRY_MS = 15L * 60 * 1000
    private const val PREFS = "cv_risk_notice"
    private const val KEY_CHECK_AT = "check_at"
    private const val KEY_POSTED_AT = "posted_at"
    private const val KEY_SET = "posted_set"
    private const val KEY_LAST_LINE = "last_line"
    private const val KEY_RETRY_AT = "retry_at"

    enum class Trigger {
        /** The keep-alive tick: acts at most once a day. */
        TICK,

        /** The phone has just started: always checks. */
        BOOT,

        /** Home was opened: only takes a notice down that no longer applies, never posts. */
        HOME,
        ;

        /** Prints as the lower-case name, the way the always-on line shows it. */
        override fun toString(): String = name.lowercase()
    }

    /** What one evaluation did, as a constant (the always-on line carries it, never text). */
    enum class Kind(private val text: String) {
        POSTED("posted"), UPDATED("updated"), NOT_SHOWN("skipped: not shown"), CANCELLED("cancelled"),
        SKIPPED("skipped"), IDLE("idle"), NOT_DUE("not due");

        override fun toString(): String = text
    }

    private class Result(val text: String, val kind: Kind, val reasons: RiskSetKey = RiskSetKey.NONE, val unknown: RiskSetKey = RiskSetKey.NONE)

    /** The reasons the last notice carried, for the Home card to keep an unreadable one (G12-A3). */
    fun postedSet(context: Context): Set<RiskReason> = load(context).lastPostedSet

    /**
     * Runs one evaluation and returns what it did (also logged, once per change). Never throws. [reading] null means
     * "read it now"; a caller that already read passes it, with its unreadable fields intact (never a list with them dropped).
     */
    fun evaluate(
        context: Context,
        trigger: Trigger,
        now: Long = System.currentTimeMillis(),
        reading: RecordingRiskReasons.Reading? = null,
    ): String {
        val result = try {
            run(context, trigger, now, reading)
        } catch (e: Exception) {
            logFailure(context, trigger, e)
            return "failed: ${e.javaClass.simpleName}"
        }
        // The tick runs every minute and is silent unless it did something; an idle Home with an unknown is news.
        val quiet = result.kind == Kind.NOT_DUE || (result.kind == Kind.IDLE && result.unknown == RiskSetKey.NONE)
        if (!quiet) logOutcome(context, trigger, result.kind, result.reasons, result.unknown)
        return result.text
    }

    /**
     * The line is written once per real change of the decision, across triggers: a kept notice (a skip or an idle Home) with the
     * same sets is ONE line however many ticks and Home refreshes repeat it. The key and the literal template below must name the
     * same parts: the scanner needs the literal in the call, so the key is spelled out beside it.
     */
    private fun logOutcome(context: Context, trigger: Trigger, kind: Kind, reasons: RiskSetKey, unknown: RiskSetKey) {
        val group = if (kind == Kind.IDLE || kind == Kind.SKIPPED) "kept" else kind.name
        if (!changedSinceLastLine(context, "$group|$reasons|$unknown")) return
        runCatching { TransportTimeline.event(context, "risk notice ($trigger): $kind reasons=$reasons unknown=$unknown") }
        runCatching { AppLogger.i(TAG, "risk notice ($trigger): $kind reasons=$reasons unknown=$unknown") }
    }

    private fun logFailure(context: Context, trigger: Trigger, e: Exception) {
        if (!changedSinceLastLine(context, "failed|${e.javaClass.simpleName}")) return
        runCatching { TransportTimeline.event(context, "risk notice ($trigger): failed (${e.javaClass.simpleName})") }
        runCatching { AppLogger.w(TAG, "risk notice ($trigger): failed (${e.javaClass.simpleName})") }
    }

    /** True when [key] differs from the last one written. */
    private fun changedSinceLastLine(context: Context, key: String): Boolean {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.getString(KEY_LAST_LINE, null) == key) return false
        p.edit().putString(KEY_LAST_LINE, key).apply()
        return true
    }

    private fun run(context: Context, trigger: Trigger, now: Long, given: RecordingRiskReasons.Reading?): Result {
        val state = load(context)
        when (trigger) {
            Trigger.TICK -> {
                if (backedOff(context, now)) return Result("not due: backing off after an unreadable reading", Kind.NOT_DUE)
                if (!RecordingRiskNoticePolicy.isCheckDue(state, now, atBoot = false)) return Result("not due: checked less than a day ago", Kind.NOT_DUE)
            }
            Trigger.HOME -> if (state.lastPostedSet.isEmpty()) return Result("idle: no notice is up", Kind.IDLE)
            Trigger.BOOT -> Unit
        }
        val reading = given ?: RecordingRiskReasons.readRaw(context)
        val eligible = RecordingRiskReasons.forNotice(RecordingRiskReasons.fromReading(reading))
        val unknown = RecordingRiskReasons.unknownForNotice(reading)
        val recordingOff = runCatching { AppPreferences(context).getRecordingState() == RecordingState.STOPPED }.getOrDefault(false)
        val decision = RecordingRiskNoticePolicy.decide(state, now, eligible, unknown, recordingOff)
        val reasonsKey = RiskSetKey.of(eligible)
        val unknownKey = RiskSetKey.of(unknown)
        // Home only takes a stale notice down; anything else it leaves to the daily check.
        if (trigger == Trigger.HOME && decision !is RecordingRiskNoticePolicy.Decision.Cancel) {
            return Result("idle: notice still applies", Kind.IDLE, reasonsKey, unknownKey)
        }
        setRetry(context, if (decision is RecordingRiskNoticePolicy.Decision.Skip && !decision.moveCheck) now + RETRY_MS else 0L)
        val names = eligible.joinToString(",") { it.name }.ifEmpty { "none" }
        return when (decision) {
            is RecordingRiskNoticePolicy.Decision.Post -> {
                val shown = post(context, decision.reasons)
                if (!shown) {
                    save(context, RecordingRiskNoticePolicy.nextState(state, RecordingRiskNoticePolicy.Decision.Skip("not shown"), now))
                    Result("skipped: could not be shown, will try at the next check (reasons=$names)", Kind.NOT_SHOWN, reasonsKey, unknownKey)
                } else {
                    save(context, RecordingRiskNoticePolicy.nextState(state, decision, now))
                    val kind = if (decision.updating) Kind.UPDATED else Kind.POSTED
                    Result("$kind (reasons=$names)", kind, reasonsKey, unknownKey)
                }
            }
            is RecordingRiskNoticePolicy.Decision.Cancel -> {
                SilentFailureNotifier.clearRecordingAtRisk(context)
                save(context, RecordingRiskNoticePolicy.nextState(state, decision, now))
                Result("cancelled: ${decision.why} (reasons=$names)", Kind.CANCELLED, reasonsKey, unknownKey)
            }
            is RecordingRiskNoticePolicy.Decision.Skip -> {
                save(context, RecordingRiskNoticePolicy.nextState(state, decision, now))
                Result("skipped: ${decision.why} (reasons=$names)", Kind.SKIPPED, reasonsKey, unknownKey)
            }
        }
    }

    /** True while the next read of an unreadable reason is not yet due. A clock that went back (retry too far ahead) does not hold it. */
    private fun backedOff(context: Context, now: Long): Boolean {
        val retryAt = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_RETRY_AT, 0L)
        return retryAt in (now + 1)..(now + RETRY_MS)
    }

    private fun setRetry(context: Context, at: Long) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(KEY_RETRY_AT, at).apply()
    }

    private fun post(context: Context, reasons: List<RiskReason>): Boolean {
        val localized = LocalizedContext.of(context)
        return SilentFailureNotifier.warnRecordingAtRisk(
            context,
            title = localized.getString(R.string.risk_notice_title),
            text = RecordingRiskNoticePolicy.noticeText(reasons.map { localized.getString(it.shortTextRes) }),
            actionLabel = localized.getString(R.string.risk_notice_action),
        )
    }

    private fun load(context: Context): RecordingRiskNoticePolicy.State {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return RecordingRiskNoticePolicy.State(
            lastCheckAt = p.getLong(KEY_CHECK_AT, 0L),
            lastPostedAt = p.getLong(KEY_POSTED_AT, 0L),
            lastPostedSet = RecordingRiskNoticePolicy.parseSet(p.getString(KEY_SET, null)),
        )
    }

    private fun save(context: Context, state: RecordingRiskNoticePolicy.State) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_CHECK_AT, state.lastCheckAt)
            .putLong(KEY_POSTED_AT, state.lastPostedAt)
            .putString(KEY_SET, RecordingRiskNoticePolicy.formatSet(state.lastPostedSet))
            .apply()
    }
}
