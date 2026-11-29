/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.KeptSwitchApprover
import com.baba.callvault.server.KeptSwitchOutcome
import com.baba.callvault.server.KeptSwitchResult
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.KeepAliveLines

/**
 * The Wi-Fi approval lines of Shizuku mode as typed lines (BabApps #484 R3), one template per outcome, and a parser for the same
 * words when they arrive as TEXT from the recorder ([com.baba.callvault.server.WifiJoinEvent], [com.baba.callvault.server.KeptSwitchReport]).
 * The recorder's text is OUR text, so it is parsed against the closed shapes below, never skeletoned; only a shape's exception tail
 * (foreign Android text) and a line that matches no shape fall back to a skeleton. The parser splits on the template's own literals (no
 * regex, so no backtracking cost) and checks every value against its kind before it becomes an [Arg].
 * Deliberate byte difference: the masked access point (all but its last two octets hidden) prints as a salted key, so no part of an address is logged.
 */
internal object KeptSwitchLines {

    private enum class K { AP, MS, SEC, WINDOW, PID, NET, TAIL }

    private class Shape(val outcome: KeptSwitchOutcome, val warn: Boolean, val template: KeepAliveLines, vararg val kinds: K)

    private class NoteShape(val template: KeepAliveLines, vararg val kinds: K)

    private val SHAPES = listOf(
        Shape(KeptSwitchOutcome.APPROVED_RESTORED_OFF, false, KeepAliveLines.KS_APPROVED_RESTORED_OFF, K.AP, K.MS),
        Shape(KeptSwitchOutcome.APPROVED_RESTORE_FAILED, true, KeepAliveLines.KS_APPROVED_RESTORE_FAILED, K.AP, K.MS),
        Shape(KeptSwitchOutcome.APPROVED_RESTORE_NOT_CONFIRMED, true, KeepAliveLines.KS_APPROVED_RESTORE_NOT_CONFIRMED, K.AP, K.MS, K.WINDOW, K.AP),
        Shape(KeptSwitchOutcome.APPROVAL_FAILED, true, KeepAliveLines.KS_APPROVAL_FAILED, K.AP),
        Shape(KeptSwitchOutcome.ALREADY_APPROVED, false, KeepAliveLines.KS_ALREADY_APPROVED, K.AP),
        Shape(KeptSwitchOutcome.ALREADY_TRUSTED_BY_ANDROID, false, KeepAliveLines.KS_ALREADY_TRUSTED_BY_ANDROID, K.AP),
        Shape(KeptSwitchOutcome.NOT_TCP_MODE, false, KeepAliveLines.KS_NOT_TCP_MODE),
        Shape(KeptSwitchOutcome.WIRELESS_DEBUGGING_TURNED_ON_MEANWHILE, false, KeepAliveLines.KS_WIRELESS_DEBUGGING_TURNED_ON_MEANWHILE, K.AP),
        Shape(KeptSwitchOutcome.WIRELESS_DEBUGGING_ON, false, KeepAliveLines.KS_WIRELESS_DEBUGGING_ON, K.AP),
        Shape(KeptSwitchOutcome.WIRELESS_DEBUGGING_UNREADABLE, true, KeepAliveLines.KS_WIRELESS_DEBUGGING_UNREADABLE),
        Shape(KeptSwitchOutcome.NO_WIFI_IDENTITY, false, KeepAliveLines.KS_NO_WIFI_IDENTITY),
        Shape(KeptSwitchOutcome.LEFTOVER_RESTORED_OFF, false, KeepAliveLines.KS_LEFTOVER_RESTORED_OFF, K.AP),
        Shape(KeptSwitchOutcome.LEFTOVER_RESTORE_FAILED, true, KeepAliveLines.KS_LEFTOVER_RESTORE_FAILED, K.AP),
        Shape(KeptSwitchOutcome.LEFTOVER_EXPIRED_LEFT_ON, true, KeepAliveLines.KS_LEFTOVER_EXPIRED_LEFT_ON, K.AP, K.AP, K.SEC),
        Shape(KeptSwitchOutcome.TRUSTED_WIRELESS_DEBUGGING_ON, true, KeepAliveLines.KS_TRUSTED_WIRELESS_DEBUGGING_ON, K.AP),
        Shape(KeptSwitchOutcome.INTERRUPTED_RESTORED_OFF, true, KeepAliveLines.KS_INTERRUPTED_RESTORED_OFF, K.AP, K.MS),
        Shape(KeptSwitchOutcome.INTERRUPTED_LEFT_ON, true, KeepAliveLines.KS_INTERRUPTED_LEFT_ON, K.AP),
        Shape(KeptSwitchOutcome.INTERRUPTED_STILL_OFF, true, KeepAliveLines.KS_INTERRUPTED_STILL_OFF, K.AP, K.WINDOW),
        Shape(KeptSwitchOutcome.INTERRUPTED_STATE_UNKNOWN, true, KeepAliveLines.KS_INTERRUPTED_STATE_UNKNOWN, K.AP),
    )

    private val NOTES = listOf(
        NoteShape(KeepAliveLines.KN_STOPPED),
        NoteShape(KeepAliveLines.KN_STILL),
        NoteShape(KeepAliveLines.KN_WATCHING, K.PID),
        NoteShape(KeepAliveLines.KN_WATCH_FAILED, K.TAIL),
        NoteShape(KeepAliveLines.KN_AVAILABLE, K.NET, K.SEC),
        NoteShape(KeepAliveLines.KN_AVAILABLE_FOLDED, K.NET, K.SEC, K.NET),
        NoteShape(KeepAliveLines.KN_CONFIRM_THREW, K.TAIL),
        NoteShape(KeepAliveLines.KN_CONFIRM_NO_ANSWER),
        NoteShape(KeepAliveLines.KN_NO_LONGER_WANTED),
        NoteShape(KeepAliveLines.KN_CHECK_THREW, K.TAIL),
        NoteShape(KeepAliveLines.KN_UNREGISTER_FAILED, K.TAIL),
    )

    private val BY_OUTCOME = SHAPES.associateBy { it.outcome }

    /** A tail longer than this is cut (not refused): the sentence around it is ours and stays typed. */
    private const val MAX_TAIL = 400
    private const val MAX_DIGITS = 9
    private const val MASK_OCTETS = 6
    private const val MASKED_OCTETS = 4
    private const val HEX_PAIR = 2

    /** How a decoded answer reads, and whether it is a warning (the same words and flags as [com.baba.callvault.server.KeptSwitchReport]). */
    fun describe(answer: KeptSwitchResult): Pair<Boolean, SafeLine> {
        val shape = BY_OUTCOME[answer.outcome]
            ?: return true to SafeLine.of(KeepAliveLines.KS_UNMAPPED, Arg.code(answer.outcome))
        val args = shape.kinds.map { kind ->
            when (kind) {
                K.AP -> ap(answer.maskedBssid.ifEmpty { "?" })
                K.MS -> Arg.ms(answer.restoreMs)
                K.SEC -> Arg.seconds(answer.restoreMs / 1000)
                K.WINDOW -> Arg.seconds(KeptSwitchApprover.LEFTOVER_WINDOW_MS / 1000)
                else -> error("no such kind in an outcome line")
            }
        }
        return shape.warn to SafeLine.of(shape.template, *args.toTypedArray())
    }

    /** The recorder's text turned back into its typed line, or null when it is none of the closed shapes. */
    fun parse(text: String): SafeLine? {
        for (s in SHAPES) typed(s.template, s.kinds, text)?.let { return it }
        for (n in NOTES) typed(n.template, n.kinds, text)?.let { return it }
        return null
    }

    private fun ap(masked: String): Arg =
        if (masked == "?") Arg.line(SafeLine.of(KeepAliveLines.KS_AP_NONE)) else Arg.key(masked)

    private fun typed(template: KeepAliveLines, kinds: Array<out K>, text: String): SafeLine? {
        val values = capture(template.text, text) ?: return null
        if (values.size != kinds.size) return null
        val args = ArrayList<Arg>(values.size)
        for ((i, kind) in kinds.withIndex()) args += arg(kind, values[i]) ?: return null
        return SafeLine.of(template, *args.toTypedArray())
    }

    private fun arg(kind: K, value: String): Arg? = when (kind) {
        K.AP -> if (isMask(value)) ap(value) else null
        K.MS -> value.takeIf { it.length <= MAX_DIGITS + 1 }?.toLongOrNull()?.let { Arg.ms(it) }
        K.SEC, K.WINDOW -> digits(value)?.let { Arg.seconds(it.toLong()) }
        K.PID -> digits(value)?.let { Arg.pid(it) }
        K.NET -> digits(value)?.let { Arg.count(it) }
        K.TAIL -> if (value.isNotEmpty()) Arg.skeleton(value.take(MAX_TAIL)) else null
    }

    private fun digits(value: String): Int? = value.takeIf { it.length in 1..MAX_DIGITS && it.all(Char::isDigit) }?.toIntOrNull()

    /** The only shape [com.baba.callvault.server.BssidPrivacy.mask] writes for a 6-octet address (four hidden octets, two shown), or the question mark of none. */
    private fun isMask(value: String): Boolean {
        if (value == "?") return true
        val octets = value.split(":")
        if (octets.size != MASK_OCTETS) return false
        return octets.withIndex().all { (i, o) ->
            if (i < MASKED_OCTETS) o == "**" else o.length == HEX_PAIR && o.all { it in '0'..'9' || it in 'a'..'f' }
        }
    }

    /** The values the  holes of [template] take in [text], or null when the literals around them do not fit. */
    private fun capture(template: String, text: String): List<String>? {
        val parts = template.split("{}")
        if (!text.startsWith(parts[0])) return null
        var pos = parts[0].length
        val out = ArrayList<String>(parts.size - 1)
        for (i in 1 until parts.size) {
            val literal = parts[i]
            val last = i == parts.size - 1
            val end = when {
                last && literal.isEmpty() -> text.length
                last -> if (text.endsWith(literal)) text.length - literal.length else return null
                else -> text.indexOf(literal, pos).also { if (it < 0) return null }
            }
            if (end < pos) return null
            out += text.substring(pos, end)
            pos = end + literal.length
        }
        return if (pos == text.length) out else null
    }
}
