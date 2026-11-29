/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import java.util.Calendar
import java.util.Locale
import com.baba.callvault.utils.safelog.templates.WdLines

/**
 * The closed words of the Wireless-debugging lines (BabApps #484 A2): a time as the old `yyyy-MM-dd HH:mm:ss`, a span in minutes, the
 * evidence verdicts, the write route, and the ledger's reasons as a closed table. Nothing here takes caller text into a line:
 * a reason or a decision outside its table reads `<other>`.
 */
internal object WdWords {

    private const val EPOCH_MIN = 1_577_836_800_000L // 2020-01-01
    private const val EPOCH_MAX = 4_102_444_800_000L // 2100-01-01
    private const val TWO_DIGITS = 10
    private const val MS_PER_MINUTE = 60_000L

    /** A closed word as an argument. */
    fun word(t: com.baba.callvault.utils.safelog.templates.LogTemplate): Arg = Arg.line(SafeLine.of(t))

    /** A wall time as `2026-11-29 09:50:12` in the phone's own zone (the old format), or `<time>` outside 2020 to 2100. */
    fun stamp(epochMs: Long): Arg {
        if (epochMs !in EPOCH_MIN..EPOCH_MAX) return WdWords.word(WdLines.WD_TIME_OTHER)
        val c = Calendar.getInstance(Locale.US).apply { timeInMillis = epochMs }
        return Arg.line(
            SafeLine.of(
                WdLines.WD_STAMP,
                Arg.count(c.get(Calendar.YEAR)), two(c.get(Calendar.MONTH) + 1), two(c.get(Calendar.DAY_OF_MONTH)),
                two(c.get(Calendar.HOUR_OF_DAY)), two(c.get(Calendar.MINUTE)), two(c.get(Calendar.SECOND)),
            ),
        )
    }

    /** The closed word for the screen in front at a change (log only, never a record). */
    fun focus(w: com.baba.callvault.server.FocusWord): Arg = Arg.line(SafeLine.of(when (w) {
        com.baba.callvault.server.FocusWord.DEVSETTINGS -> WdLines.WD_FOCUS_DEVSETTINGS
        com.baba.callvault.server.FocusWord.OTHER -> WdLines.WD_FOCUS_OTHER
        com.baba.callvault.server.FocusWord.UNKNOWN -> WdLines.WD_FOCUS_UNKNOWN
    }))

    /** The closed word for why the focus query gave no answer. */
    fun focusWhy(w: com.baba.callvault.server.FocusWhy): Arg = Arg.line(SafeLine.of(when (w) {
        com.baba.callvault.server.FocusWhy.MISSING_API -> WdLines.WD_FOCUS_MISSING_API
        com.baba.callvault.server.FocusWhy.THREW -> WdLines.WD_FOCUS_THREW
        com.baba.callvault.server.FocusWhy.TIMEOUT -> WdLines.WD_FOCUS_TIMEOUT
        com.baba.callvault.server.FocusWhy.NULL_ANSWER -> WdLines.WD_FOCUS_NULL_ANSWER
    }))

    internal fun two(n: Int): Arg = if (n < TWO_DIGITS) Arg.line(SafeLine.of(WdLines.WD_PAD0, Arg.count(n))) else Arg.count(n)

    /** Whole minutes in [ms]. */
    fun minutes(ms: Long): Arg = Arg.count((ms / MS_PER_MINUTE).toInt())

    /** The shutdown record's saved decision: a [ShutdownWdDecision], or the one saved word for a refused write. */
    fun decision(saved: String): Arg = when {
        saved == ShutdownWdRecord.DECISION_NOT_WRITTEN -> WdWords.word(WdLines.WD_SD_NOT_WRITTEN)
        else -> AdbWords.named<ShutdownWdDecision>(saved)
    }

    fun route(route: WriteRoute): AdbLines = when (route) {
        WriteRoute.RECORDER -> AdbLines.ASW_ROUTE_RECORDER
        WriteRoute.APP_SHELL -> AdbLines.ASW_ROUTE_APP_SHELL
        WriteRoute.APP_PUT -> AdbLines.ASW_ROUTE_APP_PUT
    }

    /** What the recorder's evidence said, as the old `network=.. thirdParty=.. userSurface=..` text. */
    fun evidence(e: WdEvidence): SafeLine =
        SafeLine.of(WdLines.WD_EVIDENCE, Arg.code(e.networkChange), Arg.code(e.thirdParty), Arg.code(e.userSurface))

    /** A real Wi-Fi change before an off: its kind from the closed set the keep-alive notes (else `unrecognised`) and how long before. */
    fun linkChange(e: LinkChangeEvidence): Arg {
        val kind = when (e.kind) {
            "onLost" -> WdLines.LINK_KIND_LOST
            "onAvailable" -> WdLines.LINK_KIND_AVAILABLE
            "access point or network identity changed" -> WdLines.LINK_KIND_IDENTITY
            else -> WdLines.WORD_UNRECOGNISED
        }
        return Arg.line(SafeLine.of(WdLines.LINK_CHANGE, word(kind), Arg.ms(e.msBeforeOff)))
    }

    private const val OFF_SETTLED_PREFIX = "off settled: "

    /**
     * A reason for a move of the wish, given as text by the callers that have not moved yet: a sentence of the closed table, or
     * `off settled:` with a settled verdict. Anything else reads `<other>`.
     */
    fun why(text: String): SafeLine {
        WdLines.entries.firstOrNull { it.name.startsWith("WHY_") && '{' !in it.text && it.text == text }?.let { return SafeLine.of(it) }
        if (text.startsWith(OFF_SETTLED_PREFIX)) {
            val verdict = WirelessDebuggingSettledVerdict.entries.firstOrNull { it.name == text.removePrefix(OFF_SETTLED_PREFIX) }
            if (verdict != null) return SafeLine.of(WdLines.WHY_OFF_SETTLED, Arg.code(verdict))
        }
        return SafeLine.of(AdbLines.WORD_OTHER)
    }
}
