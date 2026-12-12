/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines

/**
 * What a tap on Update does, and what the answer to the mobile-data question does (W3-G17 3.2). Blocking: call off the main thread.
 *
 * The release is pinned: the question remembers the tag it was asked about, and an answer for a release that has since changed starts
 * nothing (the next tap asks again). The install consent ([UpdateInstallConsent]) is recorded only where a job is enqueued.
 */
object UpdateTap {

    /** The question to show: [remaining] is the bytes still to fetch, null for the no-size wording. */
    data class Ask(val tag: String, val remaining: Long?)

    sealed interface Outcome {
        /** No newer release is known; nothing to do. */
        data object NothingToInstall : Outcome

        /** A job was enqueued. */
        data object Started : Outcome

        /** The big download on a metered network: ask first. */
        data class NeedsAnswer(val ask: Ask) : Outcome
    }

    /** What an answer to the question led to, for the caller and the tests. */
    enum class AnswerResult { STARTED, DISMISSED, STALE }

    fun request(context: Context, read: UpdateNetworkRead = UpdateNetworkChoice.read(context)): Outcome {
        val preferences = AppPreferences(context)
        val tag = preferences.getAvailableUpdateTag() ?: return Outcome.NothingToInstall
        val remaining = UpdateManager.bytesStillToFetch(context, tag, preferences.getAvailableUpdateSize())
        val (kind, plan) = UpdateNetworkChoice.plan(remaining, read)
        CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_TAP, Arg.code(kind), Arg.code(read)))
        return when (plan) {
            is UpdateTapPlan.Start -> { start(context, tag, plan.network); Outcome.Started }
            UpdateTapPlan.Ask -> Outcome.NeedsAnswer(Ask(tag, remaining))
        }
    }

    /** The answer: [network] null = dismissed (nothing enqueued, nothing recorded). */
    fun answer(context: Context, ask: Ask, network: UpdateDownloadNetwork?): AnswerResult {
        if (network == null) return AnswerResult.DISMISSED
        if (AppPreferences(context).getAvailableUpdateTag() != ask.tag) {
            CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_ASK_STALE))
            return AnswerResult.STALE
        }
        start(context, ask.tag, network)
        return AnswerResult.STARTED
    }

    private fun start(context: Context, tag: String, network: UpdateDownloadNetwork) {
        UpdateInstallConsent.grant(context, tag)
        UpdateScheduler.enqueueInstallNow(context, network)
    }

    /** "Use mobile data" on the waiting banner. The release shown on the banner is the one the consent is for. */
    fun useMobileData(context: Context): UseMobileResult {
        val tag = AppPreferences(context).getAvailableUpdateTag() ?: return UseMobileResult.NOT_WAITING
        val result = UpdateScheduler.useMobileDataForWaitingInstall(context, tag)
        CallEndLog.record(context, SafeLine.of(SystemLines.UPDATE_USE_MOBILE, Arg.code(result)))
        return result
    }
}
