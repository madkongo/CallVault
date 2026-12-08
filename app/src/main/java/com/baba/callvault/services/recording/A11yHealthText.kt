/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.server.A11yUidKeeper
import com.baba.callvault.server.MicMuteWatch
import com.baba.callvault.server.OtherCaptures
import com.baba.callvault.server.QuietMicStreak
import com.baba.callvault.server.PermAnswer
import com.baba.callvault.server.A11yWord
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines as V

/**
 * The recorder's accessibility-uid lines (BabApps #522), read back from the capture health into typed lines for the always-on log. The recorder writes
 * each from a fixed [V] template with words of [A11yWord]; each has an anchored regex here, bounded, with no nested quantifier. A line no regex knows is
 * left to the caller's skeleton, never dropped and never read as typed.
 */
internal object A11yHealthText {
    private const val LIST_PREFIX = "VoIP a11y "
    private const val PATH_PREFIX = "app-call mic path: "
    private const val ROOT_TEXT = "root host, list not used"
    private const val ABANDONED_TEXT = "guard act abandoned: suspended"

    private const val WORD = """([A-Z][A-Z0-9_]{1,40})"""
    private const val UIDS = """((?:u\d{1,10},){0,29}u\d{1,10})?"""

    private val LIST = Regex("""VoIP a11y $WORD \($WORD\): before=\[$UIDS] wrote=(true|false) after=\[$UIDS] result=$WORD""")
    private val PATH = Regex("""app-call mic path: $WORD \($WORD\)""")
    private val CALL_APP = Regex("""VoIP a11y call app capture $WORD: uid (\d{1,10}) source (-?\d{1,5}) silenced=$WORD at (\d{1,12})ms""")
    private val NEAR = Regex("""VoIP a11y near capture silenced=$WORD at (\d{1,12})ms""")
    private val NEAR_ROUTE = Regex("""VoIP a11y near capture route: device type (-?\d{1,5}) mic $WORD at (\d{1,12})ms""")
    private val OTHER = Regex("""VoIP a11y other capture $WORD: uid (\d{1,10}) source (-?\d{1,5}) silenced=$WORD active=$WORD at (\d{1,12})ms""")
    private val CAPPED = Regex("""VoIP a11y lines capped: $WORD""")
    private val CALLAPP_ROUTE = Regex("""VoIP a11y call app capture route: uid (\d{1,10}) device type (-?\d{1,5}) mic $WORD at (\d{1,12})ms""")
    private val TRACK = Regex("""VoIP a11y flinger track $WORD: uid (\d{1,10}) source (-?\d{1,5}) silenced=$WORD at (\d{1,12})ms""")
    private val TRACKS = Regex("""VoIP a11y flinger tracks $WORD: $WORD at (\d{1,12})ms""")
    private val PERMS = Regex("""VoIP a11y shell permissions: capture-output=$WORD concurrent-bypass=$WORD""")
    private val OWN = Regex("""VoIP a11y $WORD \(recorder uid (\d{1,10})\)""")
    private val GUARD = Regex("""VoIP a11y guard: $WORD \(call app uid (-?\d{1,10})\)""")
    private val GUARD_FINAL = Regex("""VoIP a11y guard: $WORD final: (\d{1,7}) unread since the last line, (\d{1,7}) in all""")
    private val GUARD_READ = Regex("""VoIP a11y guard: $WORD \(call app uid (-?\d{1,10}), read $WORD, (\d{1,7}) unread since the last line, (\d{1,7}) in all\)""")

    fun linesIn(health: String?): List<String> =
        health?.lineSequence()?.map { it.trim() }?.filter { it.startsWith(LIST_PREFIX) || it.startsWith(PATH_PREFIX) || it == ROOT_TEXT || it == ABANDONED_TEXT }?.toList().orEmpty()

    /**
     * The health text for the debug log without the lines the always-on call-end log carries on its own (the a11y, mute, quiet and skipped-re-take lines), so a
     * call's diagnostics are written once. One line says how many were left out.
     */
    fun withoutRecorded(health: String): String {
        val recorded = (linesIn(health) + MicMuteWatch.verdictLinesIn(health) + QuietMicStreak.linesIn(health) + OtherCaptures.skippedLinesIn(health)).toSet()
        if (recorded.isEmpty()) return health
        val kept = health.lineSequence().filter { it.trim() !in recorded }.toList()
        return (kept + "(${health.lineSequence().count { it.trim() in recorded }} lines are in the call-end log)").joinToString("\n")
    }

    private fun word(name: String): A11yWord? = A11yWord.byName(name)

    private fun moment(name: String): A11yWord? = word(name)?.takeIf { it == A11yWord.FIRST_MUTE || it == A11yWord.CALL_END }

    private fun uids(text: String): Arg = A11yUidKeeper.uids(if (text.isEmpty()) emptyList() else text.split(',').map { it.removePrefix("u").toInt() })

    /** [packageOf]: the package of an app uid, asked only for the "other capture" lines (the app side has the PackageManager, the recorder's line has the uid only). */
    fun parse(text: String, packageOf: (Int) -> String? = { null }): Arg? {
        val t = RecorderHealthText.cap(text)
        if (t == ROOT_TEXT) return RecorderHealthText.line(V.RT_A11Y_ROOT)
        if (t == ABANDONED_TEXT) return RecorderHealthText.line(V.RT_A11Y_ABANDONED)
        OWN.matchEntire(t)?.let { m -> return RecorderHealthText.line(V.RT_A11Y_OWN, Arg.code(word(m.groupValues[1]) ?: return null), Arg.uid(m.groupValues[2].toInt())) }
        LIST.matchEntire(t)?.let { m ->
            val g = m.groupValues
            return RecorderHealthText.line(
                V.RT_A11Y_LIST, Arg.code(word(g[1]) ?: return null), Arg.code(word(g[2]) ?: return null), uids(g[3]), Arg.flag(g[4].toBoolean()), uids(g[5]),
                Arg.code(word(g[6]) ?: return null),
            )
        }
        PATH.matchEntire(t)?.let { m ->
            return RecorderHealthText.line(V.RT_A11Y_PATH, Arg.code(word(m.groupValues[1]) ?: return null), Arg.code(word(m.groupValues[2]) ?: return null))
        }
        CALL_APP.matchEntire(t)?.let { m ->
            val g = m.groupValues
            return RecorderHealthText.line(V.RT_A11Y_CALLAPP, Arg.code(word(g[1]) ?: return null), Arg.uid(g[2].toInt()), Arg.status(g[3].toInt()), Arg.code(word(g[4]) ?: return null), Arg.ms(g[5].toLong()))
        }
        NEAR.matchEntire(t)?.let { return RecorderHealthText.line(V.RT_A11Y_NEAR, Arg.code(word(it.groupValues[1]) ?: return null), Arg.ms(it.groupValues[2].toLong())) }
        NEAR_ROUTE.matchEntire(t)?.let { m ->
            val g = m.groupValues
            return RecorderHealthText.line(V.RT_A11Y_NEAR_ROUTE, Arg.status(g[1].toInt()), Arg.code(word(g[2])?.takeIf { it.name.startsWith("MIC_") } ?: return null), Arg.ms(g[3].toLong()))
        }
        OTHER.matchEntire(t)?.let { m ->
            val g = m.groupValues
            val uid = g[2].toInt()
            val pack = runCatching { packageOf(uid) }.getOrNull()?.takeIf { it.length in 1..200 }
            val head = Arg.code(word(g[1]) ?: return null)
            val source = Arg.status(g[3].toInt())
            val silenced = Arg.code(word(g[4]) ?: return null)
            val active = Arg.code(word(g[5]) ?: return null)
            val at = Arg.ms(g[6].toLong())
            return if (pack == null) RecorderHealthText.line(V.RT_A11Y_OTHER, head, Arg.uid(uid), source, silenced, active, at)
            else Arg.line(SafeLine.of(V.RT_A11Y_OTHER_PKG, head, Arg.uid(uid), Arg.pkg(pack), source, silenced, active, at))
        }
        PERMS.matchEntire(t)?.let { m ->
            val a = PermAnswer.entries.firstOrNull { it.name == m.groupValues[1] } ?: return null
            val b = PermAnswer.entries.firstOrNull { it.name == m.groupValues[2] } ?: return null
            return RecorderHealthText.line(V.RT_A11Y_PERMS, Arg.code(a), Arg.code(b))
        }
        CAPPED.matchEntire(t)?.let { m -> return RecorderHealthText.line(V.RT_A11Y_CAPPED, Arg.code(word(m.groupValues[1])?.takeIf { it.name.startsWith("CAP_") } ?: return null)) }
        CALLAPP_ROUTE.matchEntire(t)?.let { m ->
            val g = m.groupValues
            return RecorderHealthText.line(V.RT_A11Y_CALLAPP_ROUTE, Arg.uid(g[1].toInt()), Arg.status(g[2].toInt()), Arg.code(word(g[3])?.takeIf { it.name.startsWith("MIC_") } ?: return null), Arg.ms(g[4].toLong()))
        }
        TRACK.matchEntire(t)?.let { m ->
            val g = m.groupValues
            return RecorderHealthText.line(V.RT_A11Y_TRACK, Arg.code(moment(g[1]) ?: return null), Arg.uid(g[2].toInt()), Arg.status(g[3].toInt()), Arg.code(word(g[4]) ?: return null), Arg.ms(g[5].toLong()))
        }
        TRACKS.matchEntire(t)?.let { m ->
            val g = m.groupValues
            return RecorderHealthText.line(V.RT_A11Y_TRACKS, Arg.code(moment(g[1]) ?: return null), Arg.code(word(g[2]) ?: return null), Arg.ms(g[3].toLong()))
        }
        GUARD_FINAL.matchEntire(t)?.let { m -> return RecorderHealthText.line(V.RT_A11Y_GUARD_FINAL, Arg.code(word(m.groupValues[1]) ?: return null), Arg.count(m.groupValues[2].toInt()), Arg.count(m.groupValues[3].toInt())) }
        GUARD_READ.matchEntire(t)?.let { m -> return RecorderHealthText.line(V.RT_A11Y_GUARD_READ, Arg.code(word(m.groupValues[1]) ?: return null), Arg.uid(m.groupValues[2].toInt()), Arg.code(word(m.groupValues[3]) ?: return null), Arg.count(m.groupValues[4].toInt()), Arg.count(m.groupValues[5].toInt())) }
        GUARD.matchEntire(t)?.let { m -> return RecorderHealthText.line(V.RT_A11Y_GUARD, Arg.code(word(m.groupValues[1]) ?: return null), Arg.uid(m.groupValues[2].toInt())) }
        return null
    }
}
