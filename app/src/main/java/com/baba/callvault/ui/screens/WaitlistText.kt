/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.ui.screens

import android.content.Context
import android.text.format.DateUtils
import com.baba.callvault.R
import com.baba.callvault.services.recording.aftercall.AfterCallEngagement
import com.baba.callvault.services.recording.aftercall.AfterCallPolicy

/** The waiting-calls screen's words, in the phone's language and locale. */
internal object WaitlistText {

    private const val SEPARATOR = " · "

    /** The one line under the title, with the real period ("24 hours", "3 days") from the Settings labels. */
    fun explanation(context: Context, explain: WaitExplain): String = when (explain) {
        is WaitExplain.Keep -> context.getString(R.string.waitlist_explain_keep, context.getString(delayLabelRes(explain.hours)))
        is WaitExplain.Delete -> context.getString(R.string.waitlist_explain_delete, context.getString(delayLabelRes(explain.hours)))
        WaitExplain.Waits -> context.getString(R.string.waitlist_explain_waits)
        WaitExplain.Frozen -> context.getString(R.string.waitlist_explain_frozen)
    }

    fun left(context: Context, left: WaitLeft): String {
        val res = context.resources
        return when (left) {
            WaitLeft.Waits -> context.getString(R.string.waitlist_left_waits)
            WaitLeft.Soon -> context.getString(R.string.waitlist_left_soon)
            is WaitLeft.Minutes -> res.getQuantityString(R.plurals.waitlist_left_minutes, left.n, left.n)
            is WaitLeft.Hours -> res.getQuantityString(R.plurals.waitlist_left_hours, left.n, left.n)
            is WaitLeft.Days -> res.getQuantityString(R.plurals.waitlist_left_days, left.n, left.n)
        }
    }

    /** The name, else the number, else "<app> call", else "Call"; isolated so a Hebrew name cannot reorder the line. */
    fun title(context: Context, call: WaitCall): String =
        call.who?.let(::isolated) ?: call.number?.let(::isolated)
            ?: call.app?.let { context.getString(R.string.after_call_title_app, isolated(it)) }
            ?: context.getString(R.string.after_call_popup_call)

    /** The avatar's letter: the name's first letter, or '#' for a call with no contact. */
    fun initial(call: WaitCall): String {
        val who = call.who?.trim().orEmpty()
        if (who.isEmpty()) return "#"
        return String(Character.toChars(who.codePointAt(0))).uppercase()
    }

    /** "Incoming · 9 Dec 08:12 · 0:28": what is known, in the phone's date and time format. */
    fun detail(context: Context, call: WaitCall): String {
        val direction = when (call.direction) {
            WaitDirection.INCOMING -> context.getString(R.string.home_filter_direction_incoming)
            WaitDirection.OUTGOING -> context.getString(R.string.home_filter_direction_outgoing)
            null -> null
        }
        val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH
        val date = call.startedAtMs.takeIf { it > 0L }?.let { DateUtils.formatDateTime(context, it, flags) }
        return listOfNotNull(direction, date, AfterCallPolicy.formatDuration(call.durationMs)).joinToString(SEPARATOR)
    }

    private fun isolated(text: String): String = "\u2068$text\u2069"

    /** The "Starred" mark of an engaged call (not "Kept": it still waits, and a hand-ticked Delete removes it). */
    fun keptLabel(kind: AfterCallEngagement.Kind): Int = when (kind) {
        AfterCallEngagement.Kind.STARRED -> R.string.waitlist_kept_starred
        AfterCallEngagement.Kind.MARKED -> R.string.waitlist_kept_marked
        AfterCallEngagement.Kind.TAGGED -> R.string.waitlist_kept_tagged
        AfterCallEngagement.Kind.NOTED -> R.string.waitlist_kept_noted
        AfterCallEngagement.Kind.TRANSCRIBED -> R.string.waitlist_kept_transcribed
        AfterCallEngagement.Kind.UNREADABLE -> R.string.waitlist_kept_unreadable
    }
}
