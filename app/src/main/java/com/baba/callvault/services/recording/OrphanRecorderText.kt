/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.RecorderHealthText.cap
import com.baba.callvault.services.recording.RecorderHealthText.skeleton
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LogTemplate
import com.baba.callvault.utils.safelog.templates.OrphanLines as O
import com.baba.callvault.utils.safelog.templates.RecorderLines as R

/**
 * The recorder's call-episode count, as `CallEpisodes.fact()` writes it (`call_episodes=N unreadable=B`), typed (BabApps #484 R3B).
 * Anchored, capped before matching, no nested quantifier; any other text is a skeleton of the whole text.
 */
internal object CallEpisodesText {
    private val FACT = Regex("""call_episodes=(\d{1,6}) unreadable=([01])""")

    fun parse(text: String): Arg {
        val t = cap(text).trim()
        val m = FACT.matchEntire(t) ?: return skeleton(t)
        return Arg.line(SafeLine.of(R.RS_EP_FACT, Arg.count(m.groupValues[1].toInt()), Arg.count(m.groupValues[2].toInt())))
    }
}

/**
 * The recorder's bounded episode summary, as `EpisodeDetail.format()` writes it:
 * `episodes at +1s,+4s[,+K more][; answered at +Ns (dropped N)]; unreadable: name@+Ns,...|none; unsupported: name,...|none; sampler=not started|ok|failed`.
 * Split at `; ` into at most [MAX_PIECES] pieces, each typed by its own anchored rule; a piece no rule knows (the recorder clips the whole
 * summary at 200 characters, so a tail can be cut) is a skeleton of that piece. The signal names come from a closed table.
 */
internal object EpisodeDetailText {
    private const val MAX_PIECES = 6
    private const val MAX_ITEMS = 8
    private const val PIECE_SEP = "; "
    private const val MAX_LIST = 160
    private const val HEAD = "episodes at "
    private const val UNREADABLE = "unreadable: "
    private const val UNSUPPORTED = "unsupported: "

    /** What follows [prefix] when [p] starts with it and the rest is a list of at most [MAX_LIST] characters; else null. */
    private fun after(p: String, prefix: String): String? = p.removePrefix(prefix).takeIf { p.startsWith(prefix) && it.isNotEmpty() && it.length <= MAX_LIST }

    private val OFFSET = Regex("""\+(\d{1,9})s""")
    private val MORE = Regex("""\+(\d{1,6}) more""")
    private val ANSWERED = Regex("""answered at \+(\d{1,9})s \(dropped (\d{1,6})\)""")
    private val UNREADABLE_ITEM = Regex("""([A-Za-z -]{1,40})@\+(\d{1,9})s""")
    private val SAMPLER = Regex("""sampler=(not started|ok|failed)""")

    private val SIGNALS = setOf("audio mode", "voice-communication playback", "call signals", "foreign voice-communication recorder", "Telecom in-call flag")

    private fun line(t: LogTemplate, vararg args: Arg): Arg = Arg.line(SafeLine.of(t, *args))
    private fun word(t: LogTemplate): Arg = line(t)

    fun parse(text: String): Arg {
        val pieces = cap(text).trim().split(PIECE_SEP, limit = MAX_PIECES + 1).take(MAX_PIECES).map { piece(it) }
        return Arg.list(pieces, ListSep.SEMICOLON)
    }

    private fun piece(p: String): Arg {
        after(p, HEAD)?.let { return line(O.OS_ED_HEAD, episodes(it)) }
        ANSWERED.matchEntire(p)?.let { m -> return line(O.OS_ED_ANSWERED, Arg.seconds(m.groupValues[1].toLong()), Arg.count(m.groupValues[2].toInt())) }
        after(p, UNREADABLE)?.let { return line(O.OS_ED_UNREADABLE, unreadable(it)) }
        after(p, UNSUPPORTED)?.let { return line(O.OS_ED_UNSUPPORTED, unsupported(it)) }
        SAMPLER.matchEntire(p)?.let { m ->
            val state = when (m.groupValues[1]) {
                "ok" -> O.OS_ED_SAMPLER_OK
                "failed" -> O.OS_ED_SAMPLER_FAILED
                else -> O.OS_ED_SAMPLER_NOT_STARTED
            }
            return line(O.OS_ED_SAMPLER, word(state))
        }
        return skeleton(p)
    }

    private fun items(list: String, one: (String) -> Arg): Arg =
        if (list == "none") word(O.OS_ED_NONE) else Arg.list(list.split(',').take(MAX_ITEMS).map(one), ListSep.COMMA_TIGHT)

    private fun episodes(list: String): Arg = items(list) { item ->
        OFFSET.matchEntire(item)?.let { line(O.OS_ED_OFFSET, Arg.seconds(it.groupValues[1].toLong())) }
            ?: MORE.matchEntire(item)?.let { line(O.OS_ED_MORE, Arg.count(it.groupValues[1].toInt())) }
            ?: skeleton(item)
    }

    private fun unreadable(list: String): Arg = items(list) { item ->
        val m = UNREADABLE_ITEM.matchEntire(item)
        if (m != null && m.groupValues[1] in SIGNALS) line(O.OS_ED_UNREADABLE_ITEM, signal(m.groupValues[1]), Arg.seconds(m.groupValues[2].toLong())) else skeleton(item)
    }

    private fun unsupported(list: String): Arg = items(list) { item -> if (item in SIGNALS) signal(item) else skeleton(item) }

    private fun signal(name: String): Arg = com.baba.callvault.server.SignalWords.name(name)
}
