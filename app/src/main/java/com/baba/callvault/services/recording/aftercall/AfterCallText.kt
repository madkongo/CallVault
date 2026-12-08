/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.aftercall

import com.baba.callvault.data.settings.DistributionFreeze
import android.content.Context
import com.baba.callvault.R
import com.baba.callvault.data.recordings.RecordingsRepository
import com.baba.callvault.transcription.AudioDecoder

/**
 * How a held recording is named to the user, shared by the notification and the pop-up so the two always
 * describe the same call the same way.
 *
 * Who the call was with comes from the file name: the contact, else the number, else the app the call was
 * made in. Parsed from the name rather than carried from the call, so carrier and app calls read alike and a
 * renamed file (anonymous number filled in from the call log) is named correctly.
 */
internal object AfterCallText {

    private const val SEPARATOR = " · "

    /** "Call with Dana recorded · 4:07", "WhatsApp call recorded", or "Call recorded". */
    fun notificationTitle(context: Context, displayName: String, durationMs: Long, hideWho: Boolean = false): String {
        val (party, app) = if (hideWho) NOBODY else whoOf(displayName)
        val head = when {
            party != null -> context.getString(R.string.after_call_title_party, party)
            app != null -> context.getString(R.string.after_call_title_app, app)
            else -> context.getString(R.string.after_call_title_plain)
        }
        val duration = AfterCallPolicy.formatDuration(durationMs) ?: return head
        return head + SEPARATOR + duration
    }

    /**
     * The pop-up's line under "Keep this recording?": "Dana · 4:07". No "just now": the card can be looked at
     * long after the call, behind other calls' questions.
     */
    fun popupSubtitle(context: Context, displayName: String, durationMs: Long, hideWho: Boolean = false): String {
        val (party, app) = if (hideWho) NOBODY else whoOf(displayName)
        val who = party ?: app ?: context.getString(R.string.after_call_popup_call)
        val line = listOfNotNull(who, AfterCallPolicy.formatDuration(durationMs)).joinToString(SEPARATOR)
        // G09-A F2: while the distribution is frozen the question never states a 24-hour outcome (design 3.5, r3-M2).
        return if (DistributionFreeze.active(context)) line + SEPARATOR + context.getString(R.string.g09_frozen_question_text) else line
    }

    /** The notification's question line: the frozen wording while the distribution is frozen, else the usual one. */
    fun questionText(context: Context): String =
        context.getString(if (DistributionFreeze.active(context)) R.string.g09_frozen_question_text else R.string.after_call_question_text)

    /**
     * What happens if nobody answers, and whether the call is backed up, as extra lines under the question (BabApps #468/#548).
     * Built from the SAME effective choice the check uses, so the words are never different from the action. "Kept 6 hours after this
     * question was first shown", not a countdown, so it stays true when the question is posted again hours later (L2). Nothing while
     * the distribution is frozen (rule F2) or while Keep asking is chosen. The backup line comes from this call's own state: only a
     * call with no queued or finished Drive copy says "not backed up".
     */
    fun detailLines(context: Context, held: AfterCallDecisions.Held): String? {
        val lines = ArrayList<String>(2)
        if (!DistributionFreeze.active(context)) {
            val eff = AfterCallDecision.effectiveChoice(context)
            val period = context.getString(com.baba.callvault.ui.screens.delayLabelRes(eff.hours))
            when (eff.choice) {
                com.baba.callvault.data.AppPreferences.AfterCallUnanswered.KEEP -> lines += context.getString(R.string.after_call_auto_keep_after, period)
                com.baba.callvault.data.AppPreferences.AfterCallUnanswered.DELETE_AFTER_24H -> lines += context.getString(R.string.after_call_auto_delete_after, period)
                com.baba.callvault.data.AppPreferences.AfterCallUnanswered.WAIT -> Unit
            }
        }
        if (isNotBackedUp(held)) lines += context.getString(R.string.after_call_not_backed_up)
        return lines.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    /** True when this call has no Drive copy and none is queued: it is on this phone only until the user decides. */
    internal fun isNotBackedUp(held: AfterCallDecisions.Held): Boolean = !held.driveRouted && held.uploadedAudio == null

    /** The recording's length from its container; 0 (unknown, omitted) when it cannot be read. Blocking. */
    fun durationOf(context: Context, held: AfterCallDecisions.Held): Long =
        runCatching { AudioDecoder.durationMs(context, held.uri) }.getOrDefault(0L)

    /**
     * Who, when [hideWho]: nobody. With the app lock on, the question is asked outside the app before any unlock, so it names neither
     * the person, the number nor the calling app ("Call · 4:07"; security review 2.5.2, E9).
     */
    private val NOBODY: Pair<String?, String?> = null to null

    private fun whoOf(displayName: String): Pair<String?, String?> {
        val parsed = runCatching { RecordingsRepository.parseName(displayName) }.getOrNull()
        val party = parsed?.contactName?.takeIf { it.isNotBlank() } ?: parsed?.number?.takeIf { it.isNotBlank() }
        val app = parsed?.voipApp?.takeIf { it.isNotBlank() }
        return party?.let(::isolated) to app?.let(::isolated)
    }

    /**
     * Keeps a name's own direction from deciding the line's: a Hebrew name first made the pop-up read
     * "4:07 · דנה" in an English app (seen on the OP9, 2026-11-07). Same marks as the Recordings list uses.
     */
    private fun isolated(text: String): String = "\u2068$text\u2069"
}
