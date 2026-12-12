/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/**
 * The live calls Telecom lists, read from `dumpsys telecom` in the recorder (G03-A, BabApps #433 §2.2).
 *
 * The grammar is the one measured by E0 (2026-11-26) on SDK 30, 31, 34, 35, 36 and 37 with a managed GSM call:
 * `mCalls:` followed by one `[Call id=TC@N, state=S, tpac=ComponentInfo{pkg/cls}, <account>, ...]` line per call. What
 * varies between those versions (the account token `***` or `1`, a trailing `voip=`, the indentation, header lines above
 * `mCalls:`) is never read. The owner of a call is its `tpac` package: the app itself for a self-managed call and
 * `com.android.phone` for a carrier call. A self-managed call line does carry `prop=[ self_mng]` (measured on cv-a14 and
 * cv-a17, fixtures/g03a); it is not read, so the parser works whether or not a build prints it. SDK 34 may still show a
 * self-managed call DIALING after the app made it ACTIVE: every state but DISCONNECTED/DISCONNECTING/ABORTED is live.
 *
 * The dump holds phone numbers. Only package names and states leave this object; the text is never logged.
 */
internal object TelecomCalls {

    data class Call(val pkg: String, val state: String)

    sealed class Result {
        /** At least one live call, owner and state. */
        data class Read(val calls: List<Call>) : Result()

        /** `mCalls:` was found and lists no live call. */
        object Empty : Result() { override fun toString() = "Empty" }

        /** No dump, no `mCalls:` line, or a call line in a shape this parser does not know. Never "no call". */
        object Unread : Result() { override fun toString() = "Unread" }
    }

    /** [formatMismatch]: a call line was there but did not match; the caller says so once per recorder process. */
    data class Parsed(val result: Result, val formatMismatch: Boolean)

    private val SECTION = Regex("""^\s*mCalls:\s*$""")
    private val CALL_LINE = Regex("""\[Call id=(TC@\d+), state=([A-Z_]+), tpac=ComponentInfo\{([^/}]+)/""")
    private const val CALL_MARK = "[Call id="

    /** States in which a call is over. Every other state (ACTIVE, RINGING, DIALING, CONNECTING, ON_HOLD, NEW, ...) is live. */
    private val ENDED = setOf("DISCONNECTED", "DISCONNECTING", "ABORTED")

    /**
     * The first line that is exactly `mCalls:` (any indentation), then every following line that holds `[Call id=`, up to
     * the first non-blank line that does not. A call line that does not match the measured shape makes the whole read
     * UNREAD: a half-understood list could hide the very call that should veto a skip.
     */
    fun parse(dump: String?): Parsed {
        if (dump.isNullOrEmpty()) return Parsed(Result.Unread, false)
        val lines = dump.lines()
        val start = lines.indexOfFirst { SECTION.matches(it) }
        if (start < 0) return Parsed(Result.Unread, false)
        val live = ArrayList<Call>()
        for (line in lines.subList(start + 1, lines.size)) {
            if (line.isBlank()) continue
            if (!line.contains(CALL_MARK)) break
            val m = CALL_LINE.find(line) ?: return Parsed(Result.Unread, true)
            val state = m.groupValues[2]
            if (state !in ENDED) live += Call(m.groupValues[3], state)
        }
        return Parsed(if (live.isEmpty()) Result.Empty else Result.Read(live.distinct()), false)
    }
}
